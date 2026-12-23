package com.sabou.ddm

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Community follow prompt: once after welcome, then periodically after finished
 * downloads, matching Download Desk Manager V3 on PC (YouTube & Facebook – SaBou).
 */
object Support {
    private val STEPS = intArrayOf(50, 100, 150)
    private lateinit var prefs: SharedPreferences

    var due by mutableStateOf(false)
        private set
    var total by mutableStateOf(0)
        private set

    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        prefs = ctx.getSharedPreferences("support", Context.MODE_PRIVATE)
        total = prefs.getInt("total", 0)
        due = !prefs.getBoolean("welcomed", false) || prefs.getBoolean("due", false)
    }

    fun countDownload() {
        if (!::prefs.isInitialized) return
        total += 1
        val since = prefs.getInt("since", 0) + 1
        val step = prefs.getInt("step", 0)
        val e = prefs.edit().putInt("total", total)
        if (since >= STEPS[step % STEPS.size]) {
            e.putInt("since", 0).putInt("step", (step + 1) % STEPS.size).putBoolean("due", true)
            due = true
        } else {
            e.putInt("since", since)
        }
        e.apply()
    }

    fun seen() {
        due = false
        if (::prefs.isInitialized) prefs.edit().putBoolean("welcomed", true).putBoolean("due", false).apply()
    }
}

@Composable
fun SupportDialog() {
    if (!Support.due) return
    val ctx = LocalContext.current
    fun open(url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
        Support.seen()
    }
    Dialog(onDismissRequest = { Support.seen() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(horizontal = 22.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Ui.Card)
                .border(1.dp, Ui.Line, RoundedCornerShape(24.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(painterResource(R.drawable.ic_ddm_logo), "Download Desk Manager", Modifier.size(68.dp))
            Text(L.t("sup_title"), fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, color = Ui.Ink, textAlign = TextAlign.Center)
            if (Support.total > 0) {
                Text(L.t("sup_downloads", Support.total), color = Ui.AccentEnd, fontWeight = FontWeight.Bold, fontSize = 14.sp, textAlign = TextAlign.Center)
            }
            Text(L.t("sup_text"), color = Ui.Label, fontSize = 15.sp, textAlign = TextAlign.Center)
            SupportButton(L.t("follow_youtube"), Color(0xFFDC2626)) { open(SABOU_YOUTUBE) }
            SupportButton(L.t("follow_facebook"), Color(0xFF2563EB)) { open(SABOU_FACEBOOK) }
            Text(
                L.t("sup_later"),
                color = Ui.Muted, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { Support.seen() }.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun SupportButton(text: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(14.dp)).background(color).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp) }
}
