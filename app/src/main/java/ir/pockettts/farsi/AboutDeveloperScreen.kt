package ir.pockettts.farsi

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.pockettts.farsi.engine.OnlineNeuralTtsEngine
import ir.pockettts.farsi.engine.TtsEngine
import java.io.File

/**
 * صفحه «درباره / توسعه‌دهنده».
 *
 * صفحه تست موتور Pocket-TTS v2 (G2P + توکن‌ساز + پخش صدا + ۴ جمله مرجع) از صفحه اول
 * برداشته شده و فقط از طریق «حالت توسعه‌دهنده» در همین بخش در دسترس است.
 * هیچ تغییری در لایه موتور (engine/) اعمال نشده است.
 */
@Composable
fun AboutDeveloperScreen(
    pocketEngine: TtsEngine,
    onlineEngine: OnlineNeuralTtsEngine,
    secondaryEngine: TtsEngine,
    selectedEngineKey: String,
    onEngineKeyChange: (String) -> Unit,
    cacheDir: File,
    onPlayWav: (File) -> Unit,
    onRequestStoragePermission: () -> Unit
) {
    var developerMode by remember { mutableStateOf(false) }

    if (developerMode) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0F0F12))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(onClick = { developerMode = false }) {
                    Text("← بازگشت به «درباره»", fontSize = 12.sp)
                }
            }
            Stage1TestScreen(
                pocketEngine = pocketEngine,
                onlineEngine = onlineEngine,
                secondaryEngine = secondaryEngine,
                selectedEngineKey = selectedEngineKey,
                onEngineKeyChange = onEngineKeyChange,
                cacheDir = cacheDir,
                onPlayWav = onPlayWav,
                onRequestStoragePermission = onRequestStoragePermission
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "ℹ️ درباره برنامه",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFFFFFFF)
        )

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("کتاب صوتی فارسی", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                Text("نسخه ۱.۰.۰ — مرحله ۱", fontSize = 12.sp, color = Color(0xFFA1A1AA))
                HorizontalDivider(color = Color(0xFF27272A))
                Text(
                    "ساخت کتاب صوتی فارسی از فایل کتاب (EPUB/DOCX/TXT/HTML/SRT/RTF/PDF) با موتور آفلاین " +
                        "Pocket-TTS v2 و ۵ گوینده آنلاین، به‌همراه پلی‌یر حرفه‌ای با تایمر خواب، صدای پس‌زمینه و نشانک‌ها.",
                    fontSize = 12.sp,
                    color = Color(0xFFD4D4D8)
                )
            }
        }

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("🛠️ بخش توسعه‌دهنده", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color(0xFF34D399))
                Text(
                    "ابزارهای تست موتور (G2P، توکن‌ساز vocab_ph.tsv، پخش صدا و ۴ جمله مرجع) برای کاربر عادی پنهان است " +
                        "و فقط از این بخش در دسترس قرار می‌گیرد.",
                    fontSize = 12.sp,
                    color = Color(0xFFA1A1AA)
                )
                Button(
                    onClick = { developerMode = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFF4F4F5),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "ورود به حالت توسعه‌دهنده (تست موتور Pocket-TTS v2)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
