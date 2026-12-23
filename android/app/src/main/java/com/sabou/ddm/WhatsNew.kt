package com.sabou.ddm

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * "What's new": shown once the first time the app opens after an update.
 */
object WhatsNew {
    private val NOTES = mapOf(
        "3.0.0" to listOf(
            "🎨" to "wn_theme",
            "✂️" to "wn_clip",
            "📃" to "wn_playlist",
            "🫧" to "wn_floating",
            "📶" to "wn_wifi",
            "🗂" to "wn_tabs",
            "🕘" to "wn_history",
            "🖥" to "wn_view",
            "🖼" to "wn_photos",
            "✏️" to "wn_name",
        ),
    )

    var version by mutableStateOf<String?>(null)
        private set

    val notes: List<Pair<String, String>> get() = NOTES[version].orEmpty()

    fun init(ctx: Context) {
        val prefs = ctx.getSharedPreferences("whats_new", Context.MODE_PRIVATE)
        val now = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        } catch (_: Exception) {
            return
        }
        val current = now.versionName ?: return
        val seen = prefs.getString("seen", null)
        prefs.edit().putString("seen", current).apply()
        val updated = if (seen != null) seen != current else now.lastUpdateTime > now.firstInstallTime + 60_000
        if (updated && NOTES.containsKey(current)) {
            version = current
            if (Support.due) Support.seen()
        }
    }

    fun close() {
        version = null
    }
}

@Composable
fun WhatsNewDialog() {
    val v = WhatsNew.version ?: return
    val ctx = LocalContext.current
    fun open(url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.86f).dp
    Dialog(onDismissRequest = { WhatsNew.close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(horizontal = 18.dp)
                .fillMaxWidth()
                .heightIn(max = maxH)
                .clip(RoundedCornerShape(26.dp))
                .background(Ui.Card)
                .border(1.dp, Ui.Line, RoundedCornerShape(26.dp)),
        ) {
            Column(
                Modifier.fillMaxWidth().background(Ui.Gradient).padding(vertical = 18.dp, horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Download Desk Manager v$v", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0x33FFFFFF)).padding(horizontal = 12.dp, vertical = 2.dp),
                )
                Text(L.t("wn_title"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, modifier = Modifier.padding(top = 8.dp))
                Text(L.t("wn_sub"), color = Color(0xE6FFFFFF), fontSize = 14.sp)
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp)) {
                WhatsNew.notes.forEach { (icon, key) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Ui.Accent.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) { Text(icon, fontSize = 19.sp) }
                        Column(Modifier.weight(1f)) {
                            Text(L.t(key), fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = Ui.Ink)
                            Text(L.t(key + "_sub"), fontSize = 13.sp, color = Ui.Muted)
                        }
                    }
                    HorizontalDivider(color = Ui.Line)
                }
                Column(
                    Modifier
                        .padding(top = 12.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Ui.Soft)
                        .border(1.dp, Ui.Line, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(L.t("coded_by"), fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = Ui.AccentEnd, textAlign = TextAlign.Center)
                    Text(L.t("sup_text"), color = Ui.Label, fontSize = 13.sp, textAlign = TextAlign.Center)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FollowButton(L.t("follow_youtube"), Color(0xFFDC2626), Modifier.weight(1f)) { open(SABOU_YOUTUBE) }
                        FollowButton(L.t("follow_facebook"), Color(0xFF2563EB), Modifier.weight(1f)) { open(SABOU_FACEBOOK) }
                    }
                }
            }
            Box(
                Modifier
                    .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 16.dp)
                    .fillMaxWidth()
                    .height(50.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(Ui.Gradient)
                    .clickable { WhatsNew.close() },
                contentAlignment = Alignment.Center,
            ) { Text(L.t("wn_ok"), color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) }
        }
    }
}

@Composable
private fun FollowButton(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).background(color).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp, maxLines = 1) }
}
