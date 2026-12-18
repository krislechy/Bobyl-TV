package com.bobyl.tv

import android.app.DownloadManager
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Text

internal val startupScreens = listOf("0" to "Главная", "1" to "Новинки", "6" to "Категории", "4" to "Поиск", "3" to "Избранное", "7" to "Продолжить", "8" to "Новые серии")
private val columnOptions = (1..12).map { it.toString() to it.toString() }
private val defaultPlayers = listOf("" to "Спрашивать каждый раз", "system" to "Системный по умолчанию")
private val qualityOptions = listOf("ask" to "Спрашивать", "max" to "Максимальное") +
    listOf("360p", "480p", "720p", "1080p", "1080p Ultra").map { it to it }
private val decoderOptions = listOf("0" to "Автоматически", "1" to "HW", "4" to "HW+", "2" to "SW")
private val cacheOptions = listOf("0" to "Отключён", "15" to "15 минут", "30" to "30 минут", "60" to "1 час",
    "180" to "3 часа", "360" to "6 часов", "1440" to "24 часа")

@Composable
internal fun PlaybackSettings(player: String, choosePlayer: (String) -> Unit, columns: Int, chooseColumns: (Int) -> Unit, provider: String) {
    val context = LocalContext.current
    val model: PlaybackSettingsViewModel = viewModel()
    val state by model.state.collectAsState()
    val preferences = state.preferences
    val playerOptions = remember(state.players) { defaultPlayers + state.players }
    LaunchedEffect(model) { model.open() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsSection("Интерфейс") {
            SettingsPair(first = {
                SettingsChoice("Фильмов в строке", columnOptions, columns.toString()) { chooseColumns(it.toInt()) }
            }, second = {
                SettingsChoice("Стартовый раздел", startupScreens, preferences.startupScreen.toString()) {
                    model.setStartupScreen(it.toInt())
                }
            })
        }
        SettingsSection("Воспроизведение") {
            SettingsSingle {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        if (state.playersLoading && state.players.isEmpty()) SkeletonLoading(SkeletonLayout.Options, rows = 1, actions = 0)
                        else SettingsChoice("Плеер", playerOptions, player, choose = choosePlayer)
                    }
                    FieldAction(FieldGlyph.Refresh, if (state.playersError.isBlank()) "Обновить список плееров" else "Повторить",
                        enabled = !state.playersLoading, loading = state.playersLoading, tooltip = true) { model.refreshPlayers() }
                }
            }
            if (!state.playersLoading && state.playersError.isBlank() && player.isNotBlank() &&
                player != "system" && state.players.none { it.first == player }) {
                Text("Выбранный плеер не установлен", color = CinemaStyle.Error)
            }
            if (state.playersError.isNotBlank()) Text(state.playersError, color = CinemaStyle.Error)
            SettingsPair(first = {
                SettingsChoice("Качество", qualityOptions, preferences.quality, choose = model::setQuality)
            }, second = {
                SettingsChoice("Декодер MX Player", decoderOptions, preferences.decoder.toString()) {
                    model.setDecoder(it.toInt())
                }
            })
        }
        SettingsSection("Сериалы") {
            SettingsPair(first = {
                SettingsToggle("Список серий в MX Player", preferences.enabled(PlaybackToggle.EpisodeRelay)) {
                    model.toggle(PlaybackToggle.EpisodeRelay)
                }
            }, second = {
                SettingsToggle("Следующая серия после завершения", preferences.enabled(PlaybackToggle.AutoNext)) {
                    model.toggle(PlaybackToggle.AutoNext)
                }
            })
        }
        SettingsSection("Субтитры") {
            SettingsPair(first = {
                SettingsToggle("Предлагать субтитры", preferences.enabled(PlaybackToggle.SelectSubtitles)) {
                    model.toggle(PlaybackToggle.SelectSubtitles)
                }
            }, second = {
                SettingsToggle("Скачивать перед запуском", preferences.enabled(PlaybackToggle.LocalSubtitles)) {
                    model.toggle(PlaybackToggle.LocalSubtitles)
                }
            })
            CustomSubtitleSettings()
        }
        SettingsSection("Кэш данных") {
            SettingsSingle {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        SettingsChoice("Срок хранения", cacheOptions, preferences.cacheMinutes.toString()) {
                            model.setCacheMinutes(it.toInt())
                        }
                    }
                    FieldAction(FieldGlyph.Delete, "Очистить кэш", enabled = !state.clearingCache, loading = state.clearingCache, tooltip = true) {
                        model.clearCache()
                    }
                }
            }
        }
        SettingsSection("Загрузки") {
            SettingsSingle {
                SettingsToggle("Внешний загрузчик видео", preferences.enabled(PlaybackToggle.ExternalDownload)) {
                    model.toggle(PlaybackToggle.ExternalDownload)
                }
            }
            CinematicButton("Открыть загрузки Android", false) {
                try { context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                catch (_: Exception) { model.reportMessage("На устройстве нет экрана загрузок") }
            }
        }
        SettingsSection("Данные") {
            LegacyRatingImportSettings(provider)
            LocalDataBackupSettings(provider)
        }
        SettingsSection("О приложении") {
            CinematicButton("Поделиться отчётом об ошибке", false) {
                try {
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Бобыль — сообщение об ошибке")
                        .putExtra(Intent.EXTRA_TEXT, "Опишите проблему:\n\nБобыль ${BuildConfig.VERSION_NAME}\nСборка: ${BuildConfig.BUILD_DATE} МСК\nAndroid ${android.os.Build.VERSION.RELEASE}\nУстройство: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"), "Выберите получателя"))
                } catch (_: Exception) { model.reportMessage("На устройстве нет приложения для отправки отчёта") }
            }
            Text("Бобыль ${BuildConfig.VERSION_NAME}\nСборка от ${BuildConfig.BUILD_DATE} МСК", color = CinemaStyle.Muted, fontSize = 14.sp)
        }
        if (state.message.isNotBlank()) Text(state.message, color = CinemaStyle.Muted)
    }
}
