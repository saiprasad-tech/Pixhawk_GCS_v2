"""Transport layer: TCP server (multi-client), UDP in (multi-peer) and UDP out.

Link strings follow mavutil conventions:
    tcpin:HOST:PORT    listen for TCP clients (any number, reconnect friendly)
    udpin:HOST:PORT    bind UDP; reply to every peer that has sent us something
    udp:HOST:PORT      alias of udpin (same as mavutil)
    udpout:HOST:PORT   send UDP to HOST:PORT; replies are read on the same socket

Every connected peer is an ``Endpoint`` with its own MAVLink encoder (own
sequence numbers), its own parser and a ``state`` dict the vehicle uses for
per-link stream rates / transfers (ArduPilot keeps those per channel too).
"""
import logging
import socket
import sys
import time

from .mav import mavlink, SYSID, COMPID

log = logging.getLogger('fakevehicle')

UDP_PEER_TIMEOUT = 30.0          # forget udpin peers silent for this long
TCP_MAX_BACKLOG = 4 * 1024 * 1024  # drop whole packets if a TCP client stalls


class Endpoint(object):
    """One peer we talk to (a TCP client, a UDP peer or a udpout target)."""

    def __init__(self, link, name):
        self.link = link
        self.name = name
        self.alive = True
        self.created = time.monotonic()
        self.last_rx = 0.0
        self.rx_packets = 0
        self.dropped = 0
        self.state = {}
        self.out = bytearray()
        self.sock = None
        self.addr = None
        self.parser = mavlink.MAVLink(None)
        self.parser.robust_parsing = True
        self.reset_encoder()

    def reset_encoder(self):
        self.mav = mavlink.MAVLink(self, srcSystem=SYSID, srcComponent=COMPID)

    # file-like interface used by pymavlink's MAVLink.send()
    def write(self, buf):
        if self.alive:
            self.link.write(self, buf)

    def send(self, msg):
        if not self.alive:
            return
        try:
            self.mav.send(msg)
        except Exception:  # never let one bad packet kill the sim
            log.exception('failed to send %s to %s', msg.get_type(), self.name)

    def feed(self, data):
        try:
            msgs = self.parser.parse_buffer(data) or []
        except Exception as e:
            log.debug('parse error from %s: %s', self.name, e)
            return []
        out = [m for m in msgs if m.get_type() != 'BAD_DATA']
        if out:
            self.last_rx = time.monotonic()
            self.rx_packets += len(out)
        return out

    def __repr__(self):
        return '<Endpoint %s>' % self.name


def _disable_udp_connreset(sock):
    """Windows reports ICMP port-unreachable as WSAECONNRESET on the next recv."""
    if sys.platform == 'win32' and hasattr(socket, 'SIO_UDP_CONNRESET'):
        try:
            sock.ioctl(socket.SIO_UDP_CONNRESET, False)
        except (OSError, ValueError):
            pass


class _Link(object):
    kind = '?'

    def __init__(self, spec, factory, on_close):
        self.spec = spec
        self.factory = factory      # factory(link, name) -> Endpoint
        self.on_close = on_close    # on_close(endpoint)

    def read_sockets(self):
        return []

    def write_sockets(self):
        return []

    def endpoints(self):
        return []

    def on_readable(self, sock):
        return []

    def on_writable(self, sock):
        pass

    def flush_all(self):
        pass

    def write(self, ep, buf):
        raise NotImplementedError

    def close(self):
        pass

    def describe(self):
        return self.spec


class TcpInLink(_Link):
    kind = 'tcpin'

    def __init__(self, spec, host, port, factory, on_close):
        _Link.__init__(self, spec, factory, on_close)
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if sys.platform != 'win32':
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((host, port))
        s.listen(8)
        s.setblocking(False)
        self.sock = s
        self.host = host
        self.port = s.getsockname()[1]
        self.clients = {}

    def describe(self):
        return 'tcpin:%s:%d' % (self.host, self.port)

    def read_sockets(self):
        return [self.sock] + list(self.clients)

    def write_sockets(self):
        return [s for s, ep in self.clients.items() if ep.out]

    def endpoints(self):
        return list(self.clients.values())

    def on_readable(self, sock):
        if sock is self.sock:
            self._accept()
            return []
        ep = self.clients.get(sock)
        if ep is None:
            return []
        try:
            data = sock.recv(65536)
        except (BlockingIOError, InterruptedError):
            return []
        except OSError as e:
            self._drop(ep, str(e))
            return []
        if not data:
            self._drop(ep, 'closed by peer')
            return []
        return [(ep, m) for m in ep.feed(data)]

    def _accept(self):
        while True:
            try:
                c, addr = self.sock.accept()
            except (BlockingIOError, InterruptedError):
                return
            except OSError as e:
                log.debug('accept failed: %s', e)
                return
            c.setblocking(False)
            try:
                c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            ep = self.factory(self, 'tcp %s:%d' % (addr[0], addr[1]))
            ep.sock = c
            ep.addr = addr
            self.clients[c] = ep
            log.info('TCP client connected: %s:%d (on %s)', addr[0], addr[1], self.describe())

    def write(self, ep, buf):
        if not ep.alive:
            return
        if len(ep.out) > TCP_MAX_BACKLOG:
            ep.dropped += 1
            return
        ep.out += buf

    def _flush(self, ep):
        if not ep.out or not ep.alive:
            return
        try:
            n = ep.sock.send(ep.out)
        except (BlockingIOError, InterruptedError):
            return
        except OSError as e:
            self._drop(ep, str(e))
            return
        del ep.out[:n]

    def on_writable(self, sock):
        ep = self.clients.get(sock)
        if ep:
            self._flush(ep)

    def flush_all(self):
        for ep in list(self.clients.values()):
            self._flush(ep)

    def _drop(self, ep, why):
        if not ep.alive:
            return
        ep.alive = False
        self.clients.pop(ep.sock, None)
        try:
            ep.sock.close()
        except OSError:
            pass
        log.info('TCP client disconnected: %s (%s)', ep.name, why)
        self.on_close(ep)

    def close(self):
        for ep in list(self.clients.values()):
            self._flush(ep)
            self._drop(ep, 'shutdown')
        try:
            self.sock.close()
        except OSError:
            pass


class UdpOutLink(_Link):
    kind = 'udpout'

    def __init__(self, spec, host, port, factory, on_close):
        _Link.__init__(self, spec, factory, on_close)
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.bind(('0.0.0.0', 0))
        s.setblocking(False)
        _disable_udp_connreset(s)
        if host.endswith('.255'):
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        self.sock = s
        self.dest = (socket.gethostbyname(host), port)
        self.ep = factory(self, 'udpout %s:%d' % self.dest)
        self.ep.addr = self.dest

    def describe(self):
        return 'udpout:%s:%d' % self.dest

    def read_sockets(self):
        return [self.sock]

    def endpoints(self):
        return [self.ep]

    def on_readable(self, sock):
        out = []
        for _ in range(256):
            try:
                data, addr = sock.recvfrom(65535)
            except (BlockingIOError, InterruptedError):
                break
            except ConnectionResetError:
                continue
            except OSError:
                break
            out.extend((self.ep, m) for m in self.ep.feed(data))
        return out

    def write(self, ep, buf):
        try:
            self.sock.sendto(buf, ep.addr)
        except OSError:
            pass

    def close(self):
        self.ep.alive = False
        try:
            self.sock.close()
        except OSError:
            pass


class UdpInLink(_Link):
    kind = 'udpin'

    def __init__(self, spec, host, port, factory, on_close):
        _Link.__init__(self, spec, factory, on_close)
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((host, port))
        s.setblocking(False)
        _disable_udp_connreset(s)
        self.sock = s
        self.host = host
        self.port = s.getsockname()[1]
        self.peers = {}

    def describe(self):
        return 'udpin:%s:%d' % (self.host, self.port)

    def read_sockets(self):
        return [self.sock]

    def endpoints(self):
        now = time.monotonic()
        for addr, ep in list(self.peers.items()):
            if now - ep.last_rx > UDP_PEER_TIMEOUT:
                ep.alive = False
                del self.peers[addr]
                log.info('UDP peer timed out: %s', ep.name)
                self.on_close(ep)
        return list(self.peers.values())

    def on_readable(self, sock):
        out = []
        for _ in range(256):
            try:
                data, addr = sock.recvfrom(65535)
            except (BlockingIOError, InterruptedError):
                break
            except ConnectionResetError:
                continue
            except OSError:
                break
            ep = self.peers.get(addr)
            if ep is None:
                ep = self.factory(self, 'udp %s:%d' % addr)
                ep.addr = addr
                ep.last_rx = time.monotonic()
                self.peers[addr] = ep
                log.info('UDP peer connected: %s:%d (on %s)', addr[0], addr[1], self.describe())
            out.extend((ep, m) for m in ep.feed(data))
        return out

    def write(self, ep, buf):
        try:
            self.sock.sendto(buf, ep.addr)
        except OSError:
            pass

    def close(self):
        for ep in self.peers.values():
            ep.alive = False
        try:
            self.sock.close()
        except OSError:
            pass


def parse_link(spec):
    """Split a mavutil-style link string into (kind, host, port)."""
    s = spec.strip()
    if ':' not in s:
        raise ValueError('bad link %r (expected tcpin:/udpin:/udpout:HOST:PORT)' % spec)
    kind, rest = s.split(':', 1)
    kind = kind.lower()
    if kind == 'udp':
        kind = 'udpin'
    if kind not in ('tcpin', 'udpin', 'udpout'):
        raise ValueError('unsupported link type %r in %r (supported: tcpin, udpin, udp, udpout)'
                         % (kind, spec))
    if ':' not in rest:
        raise ValueError('link %r must be TYPE:HOST:PORT' % spec)
    host, port = rest.rsplit(':', 1)
    return kind, host or '0.0.0.0', int(port)


def create_link(spec, factory, on_close):
    kind, host, port = parse_link(spec)
    cls = {'tcpin': TcpInLink, 'udpin': UdpInLink, 'udpout': UdpOutLink}[kind]
    return cls(spec, host, port, factory, on_close)
