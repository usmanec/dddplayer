package top.rootu.dddplayer.ui.controller

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.core.view.isVisible
import top.rootu.dddplayer.logic.RemoteKeyLogic
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.SeekStepLogic
import top.rootu.dddplayer.viewmodel.PlayerViewModel
import top.rootu.dddplayer.viewmodel.SettingsViewModel

class PlayerInputHandler(
    private val viewModel: PlayerViewModel,
    private val settingsViewModel: SettingsViewModel,
    private val ui: PlayerUiController,
    private val repo: SettingsRepository,
    private val onShowMainMenu: () -> Unit,
    private val onShowControls: () -> Unit,
    private val onHideControls: () -> Unit,
    private val onResetHideTimer: () -> Unit,
    private val onShowPlaylist: () -> Unit,
    // "Вниз" на кнопке скорости: своя скорость <-> 1.00x
    private val onToggleCustomSpeed: () -> Unit
) {

    // Автоповтор нажатия: последняя стрелка и время её события (для пультов без repeatCount)
    private var lastSeekKeyCode = 0
    private var lastSeekEventTime = 0L
    private var holdRepeat = 0

    private var pendingSeekPosition: Long = -1L
    private var pendingSeekDelta: Long = 0L
    // The video the pending seek is for: the playlist may move on before the confirmation
    private var pendingMediaId: String? = null
    private val performSeekHandler = Handler(Looper.getMainLooper())
    private val performSeekRunnable = Runnable {
        dropStaleSeek()
        if (pendingSeekPosition != -1L) {
            viewModel.seekToPreviewed(pendingSeekPosition)
            ui.hideSeekOverlay()

            // Сбрасываем состояние
            pendingSeekPosition = -1L
            pendingSeekDelta = 0L

            performSeekHandler.removeCallbacksAndMessages(null) // Чистим старые отложенные сбросы

            // Через небольшую задержку разрешаем обновление UI от плеера
            performSeekHandler.postDelayed({ viewModel.isUserInteracting = false }, 500)
        }
    }

    private val cancelSeekRunnable = Runnable { cancelPendingSeek() }
    private var confirmDownTime = -1L
    private var confirmEventTime = 0L

    private fun needsConfirm() = repo.isSeekConfirmEnabled() || viewModel.isSeekWaitingForPreview

    private fun currentMediaId() = viewModel.player?.currentMediaItem?.mediaId

    /** Another video has started: the chosen moment has nothing to do with it. */
    fun dropStaleSeek() {
        if (pendingMediaId != currentMediaId()) cancelPendingSeek()
    }

    /** There is no way to confirm a seek in the PiP window. */
    fun onEnterPictureInPicture() {
        if (needsConfirm()) cancelPendingSeek()
    }

    /** The video stays where it is, the seek overlay goes away. */
    fun cancelPendingSeek() {
        if (pendingSeekPosition == -1L) return
        performSeekHandler.removeCallbacksAndMessages(null)
        pendingSeekPosition = -1L
        pendingSeekDelta = 0L
        ui.hideSeekOverlay()
        viewModel.isUserInteracting = false
        viewModel.refreshPosition()
    }

    fun handleKeyEvent(event: KeyEvent, currentFocus: View?): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false

        // 1. Навигация в настройках
        if (settingsViewModel.isSettingsPanelVisible.value == true) {
            val available = viewModel.availableSettings.value ?: emptyList()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> settingsViewModel.onMenuUp(available)
                KeyEvent.KEYCODE_DPAD_DOWN -> settingsViewModel.onMenuDown(available)
                KeyEvent.KEYCODE_DPAD_LEFT -> viewModel.changeSettingValue(settingsViewModel.currentSettingType.value!!, -1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> viewModel.changeSettingValue(settingsViewModel.currentSettingType.value!!, 1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    settingsViewModel.closePanel()
                    viewModel.saveCurrentSettings()
                }

                KeyEvent.KEYCODE_BACK -> {
                    settingsViewModel.closePanel()
                    viewModel.restoreSettings()
                }
            }
            return true
        }

        dropStaleSeek()
        // While the moment is being chosen OK goes there and Back stays; without confirmation they only save the wait
        if (pendingSeekPosition != -1L && (repo.isSeekConfirmEnabled() || repo.isSeekPreviewEnabled())) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    confirmDownTime = event.downTime
                    confirmEventTime = event.eventTime
                    performSeekRunnable.run()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    cancelPendingSeek()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> Unit
                // Any other key does its usual work, and the seek is dropped
                else -> cancelPendingSeek()
            }
        }
        // The rest of a long OK press that confirmed the seek must not pause the video
        // (some remotes send it as separate presses, see handleSeekBarSeek)
        val isOk = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (isOk && confirmDownTime != -1L) {
            if (event.downTime == confirmDownTime || event.eventTime - confirmEventTime in 0..HOLD_GAP_MS) {
                confirmEventTime = event.eventTime
                return true
            }
            confirmDownTime = -1L
        }

        // 2. Навигация в плеере
        if (ui.controlsView.isVisible) onResetHideTimer()

        // Назначенные в настройках кнопки пульта: сегмент и медиа вперёд/назад
        RemoteKeyLogic.slotFor(event.keyCode, repo::getRemoteKeyId)?.let { slot ->
            when (slot) {
                RemoteKeyLogic.Slot.NEXT_SEGMENT -> viewModel.nextChapter()
                RemoteKeyLogic.Slot.PREV_SEGMENT -> viewModel.previousChapter()
                RemoteKeyLogic.Slot.NEXT_MEDIA -> viewModel.nextTrack()
                RemoteKeyLogic.Slot.PREV_MEDIA -> viewModel.prevTrack()
            }
            onShowControls()
            return true
        }

        // Эфирный режим: OK - плейлист, Влево/Вправо - каналы, Вверх - инфопанель
        val isLiveMode = viewModel.isOverallLiveMode()
        val isOkKey = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        // OK во время выбора канала - переключаем сразу
        if (isOkKey && viewModel.confirmZap()) return true
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_LEFT && event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
            viewModel.stopZap()
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!ui.controlsView.isVisible && isLiveMode) {
                    onShowPlaylist()
                    return true
                }
                // Пока видна кнопка «Пропустить», OK пропускает сегмент; на паузе OK по-прежнему запускает видео
                if (!ui.controlsView.isVisible && viewModel.isPlaying.value == true &&
                    viewModel.activeSkipSegment.value != null && viewModel.skipActiveSegment()) return true
                if (!ui.controlsView.isVisible) {
                    when (repo.getOkButtonAction()) {
                        SettingsRepository.OK_ACTION_PAUSE -> viewModel.togglePlayPause()
                        SettingsRepository.OK_ACTION_PANEL -> onShowControls()
                        else -> { // OK_ACTION_PAUSE_PANEL (по умолчанию)
                            viewModel.togglePlayPause()
                            onShowControls()
                        }
                    }
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!ui.controlsView.isVisible) {
                    onShowControls()
                    return true
                }
                // Кнопка скорости: "Вниз" переключает свою скорость и 1.00x
                if (currentFocus?.id == R.id.button_speed) {
                    onToggleCustomSpeed()
                    onResetHideTimer()
                    return true
                }
                // Если фокус на кнопках управления, переходим в плейлист
                if (currentFocus?.id in listOf(
                        R.id.button_play_pause, R.id.button_rewind,
                        R.id.button_ffwd, R.id.button_chapter_prev, R.id.button_chapter_next
                    )
                ) {
                    onShowPlaylist()
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (ui.controlsView.isVisible && currentFocus?.id == R.id.seek_bar) {
                    onHideControls()
                    return true
                } else if (!ui.controlsView.isVisible) {
                    val action = if (isLiveMode) SettingsRepository.UP_ACTION_INFO else repo.getUpButtonAction()
                    when (action) {
                        SettingsRepository.UP_ACTION_OSD -> {
                            viewModel.prepareSettingsPanel()
                            settingsViewModel.openPanel(viewModel.availableSettings.value ?: emptyList())
                        }
                        SettingsRepository.UP_ACTION_MENU -> onShowMainMenu() // Боковое меню
                        SettingsRepository.UP_ACTION_INFO -> {
                            if (ui.topInfoPanel.isVisible) {
                                // Если панель уже есть, то показываем боковое меню
                                onShowMainMenu()
                            } else {
                                // Показать только инфопанель
                                ui.showInfoPanelOnly()
                            }
                        }
                    }
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!ui.controlsView.isVisible && isLiveMode) {
                    cancelPendingSeek()
                    viewModel.zapChannel(if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                    return true
                }
                if (!ui.controlsView.isVisible) {
                    // Пульт: сразу перематываем, HUD не показываем.
                    // Если длительность неизвестна (поток), перемотки нет — показываем панель.
                    if (!handleSeekBarSeek(event)) onShowControls()
                    return true
                }

                if (currentFocus?.id == R.id.seek_bar) {
                    handleSeekBarSeek(event)
                    onResetHideTimer()
                    return true
                }
                return false
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                viewModel.togglePlayPause()
                onShowControls()
                return true
            }

        }
        return false
    }

    private fun handleSeekBarSeek(event: KeyEvent): Boolean {
        val duration = viewModel.duration.value ?: 0L
        if (duration <= 0) return false

        val delayMillis = 500L // Серия нажатий копится до этой паузы, затем один seek

        // Also the delayed return to the player position after the previous seek
        performSeekHandler.removeCallbacksAndMessages(null)

        val gap = event.eventTime - lastSeekEventTime
        // Некоторые пульты (в т.ч. Box R) присылают автоповтор как обычное нажатие
        // с repeatCount = 0, поэтому удержание определяем еще и по интервалу между событиями
        val isHold = event.repeatCount > 0 ||
            (event.keyCode == lastSeekKeyCode && gap in 0..HOLD_GAP_MS)
        lastSeekKeyCode = event.keyCode
        lastSeekEventTime = event.eventTime
        holdRepeat = if (isHold) holdRepeat + 1 else 0

        // На удержании держим окно шире интервала автоповтора (~500 мс),
        // иначе первый повтор гоняется с отложенным seek и шаг теряется
        val seekDelay = if (isHold) 700L else delayMillis

        val step = SeekStepLogic.step(duration, holdRepeat, repo.getSeekStepMs())

        // Определяем текущую базу для перемотки.
        // Если мы уже мотаем (pendingSeekPosition != -1), то мотаем оттуда.
        // Иначе берем максимум из сикбара и позиции плеера: после seek позиция плеера
        // обновляется асинхронно и отстает, а сикбар уже стоит на цели.
        val startPos = if (pendingSeekPosition != -1L) pendingSeekPosition else maxOf(
            ui.seekBar.progress.toLong(),
            viewModel.player?.currentPosition ?: 0L
        )

        val target = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT)
            (startPos - step).coerceAtLeast(0)
        else
            (startPos + step).coerceAtMost(duration)

        // Обновляем состояние
        pendingSeekPosition = target
        pendingMediaId = currentMediaId()

        // Считаем общую дельту от реальной позиции плеера (для оверлея)
        val realPos = viewModel.player?.currentPosition ?: 0L
        pendingSeekDelta = target - realPos

        val speed = viewModel.playbackSpeed.value ?: 1.0f
        val isLive = viewModel.isLive.value ?: false
        val liveOffset = if (isLive) (duration - target).coerceAtLeast(0)  else 0L

        // Обновляем UI (но не плеер!)
        viewModel.isUserInteracting = true
        ui.seekBar.progress = target.toInt()
        ui.updateTimeLabels(target, duration, speed, isLive, liveOffset)
        ui.showSeekOverlay(pendingSeekDelta, target, duration, isLive, liveOffset, needsConfirm = needsConfirm())

        // Планируем выполнение seek через seekDelay
        // Если пользователь нажмет еще раз до этого времени, таймер сбросится
        if (needsConfirm()) performSeekHandler.postDelayed(cancelSeekRunnable, CONFIRM_TIMEOUT_MS)
        else performSeekHandler.postDelayed(performSeekRunnable, seekDelay)
        return true
    }

    fun cleanup() {
        performSeekHandler.removeCallbacksAndMessages(null)
        // The view model outlives the screen: without this the bar would not follow the player any more
        viewModel.isUserInteracting = false
    }

    private companion object {
        // Интервал между событиями короче этого — автоповтор, а не отдельное нажатие
        const val HOLD_GAP_MS = 120L
        // A forgotten seek without confirmation is dropped
        const val CONFIRM_TIMEOUT_MS = 15_000L
    }
}