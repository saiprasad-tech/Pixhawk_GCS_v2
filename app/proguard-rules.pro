# MAVLink messages are instantiated from MAVLinkPacket.unpack(); keep them if minify is enabled.
-keep class com.MAVLink.** { *; }
-keep class com.hoho.android.usbserial.** { *; }
-dontwarn org.osmdroid.**
