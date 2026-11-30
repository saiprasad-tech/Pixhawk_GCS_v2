"""MJPEG HTTP server (port 8080): ``/stream.mjpeg``, ``/snapshot.jpg``, ``/health``."""

from __future__ import annotations

import asyncio
from typing import AsyncIterator, Optional

from fastapi import FastAPI, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse, JSONResponse, Response, StreamingResponse

from .camera import FrameHub
from .util import utc_timestamp

BOUNDARY = "frame"
NO_CACHE = {
    "Cache-Control": "no-cache, no-store, must-revalidate, private, max-age=0",
    "Pragma": "no-cache",
    "Expires": "0",
}

_INDEX = """<!doctype html><html><head><meta charset="utf-8"><title>Companion camera</title>
<meta name="viewport" content="width=device-width,initial-scale=1"></head>
<body style="margin:0;background:#111;color:#ddd;font-family:sans-serif">
<p style="padding:8px">MJPEG: <a style="color:#8cf" href="/stream.mjpeg">/stream.mjpeg</a>
&middot; <a style="color:#8cf" href="/snapshot.jpg">/snapshot.jpg</a></p>
<img src="/stream.mjpeg" style="max-width:100%" alt="stream"></body></html>"""


def _unavailable(message: str) -> JSONResponse:
    return JSONResponse(
        {"success": False, "error": "service_unavailable", "message": message, "code": 503,
         "timestamp": utc_timestamp()},
        status_code=503,
        headers=NO_CACHE,
    )


def create_stream_app(hub: Optional[FrameHub], cors_origins: Optional[list[str]] = None) -> FastAPI:
    app = FastAPI(title="Pixhawk companion camera", docs_url=None, redoc_url=None, openapi_url=None)
    app.add_middleware(
        CORSMiddleware, allow_origins=cors_origins or ["*"], allow_methods=["GET"], allow_headers=["*"]
    )

    @app.get("/", response_class=HTMLResponse)
    async def index() -> HTMLResponse:
        return HTMLResponse(_INDEX, headers=NO_CACHE)

    @app.get("/health")
    async def health() -> JSONResponse:
        status = hub.status() if hub else {"backend": None, "error": "camera disabled"}
        return JSONResponse({"success": True, "status": "running" if hub else "disabled",
                             "camera": status, "timestamp": utc_timestamp()})

    @app.get("/snapshot.jpg")
    async def snapshot(overlay: bool = True) -> Response:
        if hub is None:
            return _unavailable("Camera is disabled")
        jpeg, _ = await asyncio.to_thread(hub.wait_jpeg, 0, 2.0, overlay)
        if jpeg is None:
            return _unavailable("No camera frame available")
        return Response(jpeg, media_type="image/jpeg", headers=NO_CACHE)

    @app.get("/stream.mjpeg")
    async def stream(
        overlay: bool = True,
        max_frames: int = Query(0, ge=0, description="stop after N frames (0 = endless; for testing)"),
    ) -> Response:
        if hub is None:
            return _unavailable("Camera is disabled")

        async def frames() -> AsyncIterator[bytes]:
            last_id = -1
            sent = 0
            while True:
                jpeg, fid = await asyncio.to_thread(hub.wait_jpeg, last_id, 1.0, overlay)
                if fid == last_id:
                    continue  # no new frame within the timeout
                last_id = fid
                if jpeg is None:
                    continue
                yield (
                    f"--{BOUNDARY}\r\nContent-Type: image/jpeg\r\nContent-Length: {len(jpeg)}\r\n\r\n".encode()
                    + jpeg
                    + b"\r\n"
                )
                sent += 1
                if max_frames and sent >= max_frames:
                    return

        return StreamingResponse(
            frames(), media_type=f"multipart/x-mixed-replace; boundary={BOUNDARY}", headers=NO_CACHE
        )

    return app
