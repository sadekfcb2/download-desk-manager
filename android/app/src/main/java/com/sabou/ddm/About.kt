package com.sabou.ddm

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

const val SABOU_YOUTUBE = "https://www.youtube.com/@sadeka8131"
const val SABOU_FACEBOOK = "https://www.facebook.com/njimo.jsk"
const val SABOU_GITHUB = "https://github.com/SaBou/download-desk-manager/releases/latest"

/** About Download Desk Manager (matches the PC v3 About dialog). */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler { onBack() }
    fun open(url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
    Column(Modifier.fillMaxSize().background(Ui.Page)) {
        Column(
            Modifier.weight(1f).fillMaxWidth().statusBarsPadding().verticalScroll(rememberScrollState()).padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(Ui.Card)
                    .border(1.dp, Ui.Line, RoundedCornerShape(26.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.ic_ddm_logo), "Download Desk Manager", Modifier.size(78.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Download Desk Manager", fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, color = Ui.Ink)
                Text(
                    "V3",
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Ui.Gradient)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Text(L.t("version", Updater.current(ctx)), color = Ui.Muted, fontSize = 14.sp)
            Text(L.t("coded_by"), color = Ui.AccentEnd, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)

            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Ui.Card)
                    .border(1.dp, Ui.Line, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(L.t("support_text"), color = Ui.Ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LinkButton(L.t("follow_youtube"), Color(0xFFDC2626), Color(0xFFB91C1C), Modifier.weight(1f)) { open(SABOU_YOUTUBE) }
                    LinkButton(L.t("follow_facebook"), Color(0xFF2563EB), Color(0xFF1D4ED8), Modifier.weight(1f)) { open(SABOU_FACEBOOK) }
                }
                LinkButton("⬇  " + L.t("official_page"), Ui.Soft, Ui.Soft, Modifier.fillMaxWidth(), textColor = Ui.Ink, border = true) {
                    open(SABOU_GITHUB)
                }
            }
            Text(L.t("only_official"), color = Ui.Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 8.dp))
            Spacer(Modifier.height(6.dp))
            Text(L.t("rights"), color = Ui.Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
        }
        BottomDock(L.t("about"), showLogo = true) {
            SquareButton(onBack) { Text(if (L.rtl) "→" else "←", fontSize = 18.sp, color = Ui.Ink, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun LinkButton(
    text: String,
    topColor: Color,
    botColor: Color,
    modifier: Modifier = Modifier,
    textColor: Color = Color.White,
    border: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .height(48.dp)
            .clip(shape)
            .background(Brush.horizontalGradient(listOf(topColor, botColor)))
            .then(if (border) Modifier.border(1.dp, Ui.Line, shape) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = textColor, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, maxLines = 1) }
}
