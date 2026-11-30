package com.pixhawk.gcslab.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.companion.MjpegStream
import com.pixhawk.gcslab.companion.VideoFrame
import com.pixhawk.gcslab.ui.theme.GcsColors

/** Live MJPEG video from the companion computer. */
@Composable
fun MjpegVideo(url: String, modifier: Modifier = Modifier, showStats: Boolean = true) {
    var frame by remember(url) { mutableStateOf<VideoFrame>(VideoFrame.Connecting) }
    LaunchedEffect(url) {
        MjpegStream.frames(GcsApp.instance.companion.http, url).collect { frame = it }
    }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        when (val f = frame) {
            is VideoFrame.Image -> {
                Image(f.bitmap.asImageBitmap(), contentDescription = "Camera", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                if (showStats) Text(
                    "%.0f fps".format(f.fps), fontSize = 11.sp, color = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).background(Color(0x99000000)).padding(horizontal = 4.dp),
                )
            }
            is VideoFrame.Error -> Text("Video: ${f.message}\n$url", color = GcsColors.TextDim, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            VideoFrame.Connecting -> Text("Connecting to video…", color = GcsColors.TextDim, fontSize = 12.sp)
        }
    }
}
