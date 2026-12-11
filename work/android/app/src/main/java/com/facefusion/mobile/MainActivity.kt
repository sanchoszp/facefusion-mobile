package com.facefusion.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Minimal headless-style launcher for the FaceFusion Portrait & EDTalk HTTP API server.
 *
 * No Swap/Live/Camera/Preview UI touches [PipeGuard] or [NativePipe], so the NPU stays
 * 100% dedicated to HTTP API requests, and the LAN API auto-starts on app launch.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Always prefer QNN NPU (required for face_animator + EDTalk lip_syncer)
        if (ModelPaths.forcedBackend(this) == ModelPaths.NCNN_TIER) {
            ModelPaths.setForcedBackend(this, "auto")
        }
        ModelPaths.apply(this)
        ApiService.restore(this)

        // Auto-start LAN API server immediately on launch
        if (!ApiService.running) {
            ApiService.start(this, lan = true, remember = true)
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0E1117),
                ) {
                    PortraitApiScreen()
                }
            }
        }
    }

    @Composable
    private fun PortraitApiScreen() {
        var refreshTick by remember { mutableIntStateOf(0) }
        var statusNote by remember { mutableStateOf("") }

        LaunchedEffect(Unit) {
            while (true) {
                delay(1500)
                refreshTick++
            }
        }

        val tier = remember(refreshTick, ModelDownload.finished) { ModelPaths.tier(this) }
        val modelDir = remember { ModelPaths.dir(this) }
        val missingBase = remember(refreshTick, ModelDownload.finished, tier) {
            ModelPaths.missing(this, tier, "hyperswap")
        }
        val hasAnimator = remember(refreshTick, ModelDownload.finished, tier) {
            ModelPaths.present(modelDir, tier, ModelPaths.LIVEPORTRAIT)
        }
        val hasEdtalk = remember(refreshTick, ModelDownload.finished, tier) {
            ModelPaths.present(modelDir, tier, "edtalk")
        }
        val holder = PipeGuard.holder
        val heldSecs = PipeGuard.heldForMs() / 1000L

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Portrait & EDTalk API",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFE6EDF3),
                    )
                    Text(
                        text = "NPU tier: $tier  •  " + if (holder == null) "Свободен" else "Занят: $holder (${heldSecs}с)",
                        fontSize = 12.sp,
                        color = Color(0xFF8B949E),
                    )
                }
                Box(
                    modifier = Modifier
                        .background(
                            if (ApiService.running) Color(0xFF1B4332) else Color(0xFF4A1C1C),
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = if (ApiService.running) "ONLINE" else "STOPPED",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (ApiService.running) Color(0xFF52B788) else Color(0xFFFF6B6B),
                    )
                }
            }

            // Address & Controls
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF161B22), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (ApiService.running) ApiService.address else "Сервер остановлен",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    color = Color(0xFF58A6FF),
                )
                if (!ApiService.error.isNullOrBlank()) {
                    Text(
                        text = "Ошибка: ${ApiService.error}",
                        fontSize = 12.sp,
                        color = Color(0xFFFF6B6B),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            if (ApiService.running) ApiService.stop(this@MainActivity)
                            else ApiService.start(this@MainActivity, lan = true, remember = true)
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (ApiService.running) Color(0xFF8B2635) else Color(0xFF238636),
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(if (ApiService.running) "Стоп API" else "Старт API")
                    }
                    OutlinedButton(
                        onClick = {
                            val wasBusy = PipeGuard.forceReset()
                            runCatching { NativePipe.release() }
                            statusNote = if (wasBusy) "Зависший лок сброшен + NPU освобождён" else "NPU освобождён"
                            refreshTick++
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Reset / NPU")
                    }
                }
                if (statusNote.isNotEmpty()) {
                    Text(text = statusNote, fontSize = 11.sp, color = Color(0xFF52B788))
                }
            }

            // Models status & quick download
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF161B22), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Модели ($tier)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFE6EDF3),
                )
                Text(
                    text = "База + Gate: " + if (missingBase.isEmpty()) "OK" else "Нет: ${missingBase.joinToString()}",
                    fontSize = 12.sp,
                    color = if (missingBase.isEmpty()) Color(0xFF52B788) else Color(0xFFFFB703),
                )
                Text(
                    text = "face_animator (LivePortrait): " + if (hasAnimator) "OK" else "Не скачана",
                    fontSize = 12.sp,
                    color = if (hasAnimator) Color(0xFF52B788) else Color(0xFFFFB703),
                )
                Text(
                    text = "lip_syncer (EDTalk): " + if (hasEdtalk) "OK" else "Не скачана",
                    fontSize = 12.sp,
                    color = if (hasEdtalk) Color(0xFF52B788) else Color(0xFFFFB703),
                )

                if (ModelDownload.running) {
                    val frac = if (ModelDownload.totalBytes > 0L) {
                        (ModelDownload.doneBytes.toFloat() / ModelDownload.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    Text(
                        text = "Загрузка ${ModelDownload.currentName} (${ModelDownload.doneBytes / 1048576} / ${ModelDownload.totalBytes / 1048576} MB)",
                        fontSize = 11.sp,
                        color = Color(0xFF8B949E),
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (missingBase.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    val chain = ModelPaths.tierChain(this@MainActivity).joinToString(",")
                                    DownloadService.start(this@MainActivity, chain)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("База", fontSize = 12.sp)
                            }
                        }
                        if (!hasAnimator) {
                            OutlinedButton(
                                onClick = {
                                    val chain = ModelPaths.tierChain(this@MainActivity).joinToString(",")
                                    DownloadService.start(this@MainActivity, chain, ModelPaths.filesFor(tier, ModelPaths.LIVEPORTRAIT))
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Animator", fontSize = 12.sp)
                            }
                        }
                        if (!hasEdtalk) {
                            OutlinedButton(
                                onClick = {
                                    val chain = ModelPaths.tierChain(this@MainActivity).joinToString(",")
                                    DownloadService.start(this@MainActivity, chain, ModelPaths.filesFor(tier, "edtalk"))
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("EDTalk", fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (!ModelDownload.error.isNullOrBlank()) {
                    Text(
                        text = "Ошибка загрузки: ${ModelDownload.error}",
                        fontSize = 11.sp,
                        color = Color(0xFFFF6B6B),
                    )
                }
            }

            // Live API log
            Text(
                text = "Лог API-сервера",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF8B949E),
            )
            val scroll = rememberScrollState()
            LaunchedEffect(ApiService.log) {
                withContext(Dispatchers.Main) {
                    scroll.scrollTo(scroll.maxValue)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF0A0D12), RoundedCornerShape(10.dp))
                    .padding(10.dp)
                    .verticalScroll(scroll),
            ) {
                Text(
                    text = ApiService.log.ifEmpty { "Ожидание запросов на /animate, /source, /swap_video, /unload, /reset..." },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = Color(0xFFC9D1D9),
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}
