// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.AlertDialog
import android.graphics.Matrix
import android.os.*
import android.view.*
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.metallic.chiaki.R
import com.metallic.chiaki.common.BitrateDialog
import com.metallic.chiaki.common.Gamepad
import com.metallic.chiaki.common.PinPickerView
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.viewModelFactory
import com.metallic.chiaki.common.isTv
import com.metallic.chiaki.common.withGamepadNav
import com.metallic.chiaki.databinding.ActivityStreamBinding
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.session.*
import com.metallic.chiaki.touchcontrols.DefaultTouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchpadOnlyFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlin.math.min

private sealed class DialogContents
private object StreamQuitDialog: DialogContents()
private object CreateErrorDialog: DialogContents()
private object PinRequestDialog: DialogContents()
private object StreamMenuDialog: DialogContents()

class StreamActivity : AppCompatActivity()
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		private const val HIDE_UI_TIMEOUT_MS = 2000L
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var binding: ActivityStreamBinding
	private lateinit var insetsController: WindowInsetsControllerCompat

	private val uiVisibilityHandler = Handler(Looper.getMainLooper())

	/** No touchscreen (Fire TV): no on-screen controls, no touch overlay, menu via controller combo. */
	private var tvMode = false

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		Gamepad.loadSettings(this)
		tvMode = isTv

		val connectInfo = IntentCompat.getParcelableExtra(intent, EXTRA_CONNECT_INFO, ConnectInfo::class.java)
		if(connectInfo == null)
		{
			finish()
			return
		}

		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]

		viewModel.input.observe(this)
		viewModel.input.menuRequestedCallback = { showStreamMenu() }

		if(tvMode)
		{
			viewModel.setOnScreenControlsEnabled(false)
			viewModel.setTouchpadOnlyEnabled(false)
		}

		binding = ActivityStreamBinding.inflate(layoutInflater)
		setContentView(binding.root)
		if(tvMode)
		{
			binding.overlay.isGone = true
			// DualSense touchpad: capture the pointer so its fingers/click reach the stream instead of moving a cursor
			if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
			{
				binding.root.isFocusable = true
				binding.root.isFocusableInTouchMode = true
				binding.root.setOnCapturedPointerListener { _, event -> viewModel.input.onCapturedPointerEvent(event) }
			}
			if(savedInstanceState == null)
				Toast.makeText(this, R.string.stream_menu_hint, Toast.LENGTH_LONG).show()
			if(viewModel.preferences.force60Hz)
				preferRefreshRate60()
		}
		updateStatsOverlay()

		WindowCompat.setDecorFitsSystemWindows(window, false)
		insetsController = WindowCompat.getInsetsController(window, window.decorView)
		insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

		ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
			val systemBars = insets.isVisible(WindowInsetsCompat.Type.systemBars())
			if(systemBars)
				showOverlay()
			else
				hideOverlay()
			insets
		}

		viewModel.onScreenControlsEnabled.observe(this, Observer {
			if(binding.onScreenControlsSwitch.isChecked != it)
				binding.onScreenControlsSwitch.isChecked = it
			if(binding.onScreenControlsSwitch.isChecked)
				binding.touchpadOnlySwitch.isChecked = false
		})
		binding.onScreenControlsSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setOnScreenControlsEnabled(isChecked)
			showOverlay()
		}

		viewModel.touchpadOnlyEnabled.observe(this, Observer {
			if(binding.touchpadOnlySwitch.isChecked != it)
				binding.touchpadOnlySwitch.isChecked = it
			if(binding.touchpadOnlySwitch.isChecked)
				binding.onScreenControlsSwitch.isChecked = false
		})
		binding.touchpadOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setTouchpadOnlyEnabled(isChecked)
			showOverlay()
		}

		binding.displayModeToggle.addOnButtonCheckedListener { _, _, _ ->
			adjustStreamViewAspect()
			showOverlay()
		}

		//viewModel.session.attachToTextureView(textureView)
		viewModel.session.attachToSurfaceView(binding.surfaceView)
		viewModel.session.state.observe(this, Observer { this.stateChanged(it) })
		adjustStreamViewAspect()

		if(Preferences(this).rumbleEnabled)
		{
			@Suppress("DEPRECATION")
			val deviceVibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator?
			var lastVibrator: Vibrator? = null
			viewModel.session.rumbleState.observe(this, Observer {
				val vibrator = controllerVibrator() ?: deviceVibrator?.takeIf { v -> v.hasVibrator() }
				if(lastVibrator !== vibrator)
					lastVibrator?.cancel()
				lastVibrator = vibrator
				vibrator ?: return@Observer
				val amplitude = min(255, (it.left.toInt() + it.right.toInt()) / 2)
				vibrator.cancel()
				if(amplitude == 0)
					return@Observer
				if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
					vibrator.vibrate(VibrationEffect.createOneShot(1000, amplitude))
				else
					@Suppress("DEPRECATION")
					vibrator.vibrate(1000)
			})
		}
	}

	/**
	 * Fire TV in Europe often outputs 50 Hz: a 60 fps stream then judders and gets an extra frame
	 * of latency. Ask the TV for a 60 Hz mode with the same resolution while streaming
	 * (Android restores the previous mode when the activity closes).
	 */
	private fun preferRefreshRate60()
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.M)
			return
		@Suppress("DEPRECATION")
		val display = windowManager.defaultDisplay
		val current = display.mode
		// 60 or 120 Hz already shows 60 fps evenly, and 120 Hz has a shorter scanout: keep it.
		val ratio = current.refreshRate / 60f
		if(ratio >= 0.98f && kotlin.math.abs(ratio - kotlin.math.round(ratio)) < 0.02f)
			return
		val best = display.supportedModes
			.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
			.minByOrNull { kotlin.math.abs(it.refreshRate - 60f) } ?: return
		if(kotlin.math.abs(best.refreshRate - 60f) > 1f || best.modeId == current.modeId)
			return
		window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
	}

	// --- statistics overlay -------------------------------------------------------------------

	private val statsCalculator = com.metallic.chiaki.session.StreamStatsCalculator()
	private val statsRunnable = object: Runnable {
		override fun run()
		{
			statsCalculator.update(viewModel.session.rawStats())?.let { s ->
				binding.statsTextView.text = getString(R.string.stream_stats,
					s.decodeMsAvg, s.decodeMsMax, s.fps, s.rttMs, s.bitrateMbps, s.packetLossPercent,
					s.droppedPerSecond, s.lostPerSecond,
					getString(if(s.lowLatencyDecoder) R.string.stream_stats_yes else R.string.stream_stats_no))
			}
			uiVisibilityHandler.postDelayed(this, 1000)
		}
	}

	private fun updateStatsOverlay()
	{
		val enabled = viewModel.preferences.statsOverlay
		binding.statsTextView.isVisible = enabled
		uiVisibilityHandler.removeCallbacks(statsRunnable)
		if(enabled)
		{
			binding.statsTextView.setText(R.string.stream_stats_waiting)
			uiVisibilityHandler.post(statsRunnable)
		}
	}

	/** Vibrator of the game controller in use (DualSense rumble), if Fire OS exposes one. */
	private fun controllerVibrator(): Vibrator?
	{
		val device = InputDevice.getDevice(viewModel.input.lastGamepadDeviceId) ?: return null
		val vibrator = if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
			device.vibratorManager.defaultVibrator
		else
			@Suppress("DEPRECATION")
			device.vibrator
		return vibrator.takeIf { it.hasVibrator() }
	}

	private fun showStreamMenu()
	{
		if(dialogContents != null || isFinishing)
			return
		val modeIds = listOf(R.id.display_mode_normal_button, R.id.display_mode_zoom_button, R.id.display_mode_stretch_button)
		val modeNames = listOf(R.string.stream_display_mode_fit, R.string.stream_display_mode_zoom, R.string.stream_display_mode_stretch)
		val currentMode = modeIds.indexOf(binding.displayModeToggle.checkedButtonId).coerceAtLeast(0)
		val nextMode = (currentMode + 1) % modeIds.size
		val actions = mutableListOf<Pair<String, () -> Unit>>(
			getString(R.string.stream_menu_resume) to {},
			getString(R.string.stream_menu_send_ps) to { viewModel.input.pulseButton(ControllerState.BUTTON_PS) },
			getString(R.string.stream_menu_send_touchpad) to { viewModel.input.pulseButton(ControllerState.BUTTON_TOUCHPAD) })
		// Create is used as touchpad: keep a way to press the real Create button
		if(Gamepad.touchpadAlt == Gamepad.TouchpadAlt.CREATE)
			actions.add(getString(R.string.stream_menu_send_create) to { viewModel.input.pulseButton(ControllerState.BUTTON_SHARE) })
		actions.add(getString(R.string.stream_menu_display_mode, getString(modeNames[currentMode]), getString(modeNames[nextMode])) to
				{ binding.displayModeToggle.check(modeIds[nextMode]) })
		actions.add(getString(R.string.stream_menu_bitrate, viewModel.session.connectInfo.videoProfile.bitrate / 1000) to
				{ binding.root.post { showStreamBitrateDialog() } })
		actions.add(getString(if(viewModel.preferences.statsOverlay) R.string.stream_menu_stats_hide else R.string.stream_menu_stats_show) to {
			viewModel.preferences.statsOverlay = !viewModel.preferences.statsOverlay
			updateStatsOverlay()
		})
		actions.add(getString(R.string.stream_menu_disconnect) to { finish() })
		val menuDialog = MaterialAlertDialogBuilder(this)
			.setTitle(R.string.stream_menu_title)
			.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
			.create()
			.withGamepadNav()
		menuDialog.setOnDismissListener {
			if(dialogContents == StreamMenuDialog)
				dialog = null
			hideSystemUI()
		}
		dialog = menuDialog
		dialogContents = StreamMenuDialog
		menuDialog.show()
	}

	/** Change the bitrate during the game: saved as the new default, then the session reconnects. */
	private fun showStreamBitrateDialog()
	{
		if(dialogContents != null || isFinishing)
			return
		val preferences = viewModel.preferences
		val current = viewModel.session.connectInfo.videoProfile.bitrate
		val bitrateDialog = BitrateDialog.show(this, getString(R.string.stream_bitrate_title), current, preferences.bitrateAuto) {
			preferences.bitrate = it
			val newBitrate = it ?: preferences.bitrateAuto
			if(newBitrate != current)
				viewModel.session.reconnectWithBitrate(newBitrate)
		}
		bitrateDialog.setOnDismissListener {
			if(dialogContents == StreamMenuDialog)
				dialog = null
			hideSystemUI()
		}
		dialog = bitrateDialog
		dialogContents = StreamMenuDialog
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed()
	{
		if(tvMode)
			showStreamMenu()
		else
			@Suppress("DEPRECATION")
			super.onBackPressed()
	}

	private var controlsJob: Job? = null

	override fun onAttachFragment(fragment: Fragment)
	{
		super.onAttachFragment(fragment)
		if(fragment is TouchControlsFragment)
		{
			controlsJob?.cancel()
			controlsJob = fragment.controllerState
				.onEach { viewModel.input.touchControllerState = it }
				.launchIn(lifecycleScope)
			fragment.onScreenControlsEnabled = viewModel.onScreenControlsEnabled
			if(fragment is TouchpadOnlyFragment)
				fragment.touchpadOnlyEnabled = viewModel.touchpadOnlyEnabled
		}
	}

	override fun onResume()
	{
		super.onResume()
		hideSystemUI()
		viewModel.session.resume()
	}

	override fun onPause()
	{
		super.onPause()
		viewModel.session.pause()
	}

	override fun onDestroy()
	{
		super.onDestroy()
		controlsJob?.cancel()
		uiVisibilityHandler.removeCallbacks(statsRunnable)
		if(::viewModel.isInitialized)
			viewModel.input.menuRequestedCallback = null
	}

	private fun reconnect()
	{
		viewModel.session.shutdown()
		viewModel.session.resume()
	}

	private val hideSystemUIRunnable = Runnable { hideSystemUI() }

	private fun showOverlay()
	{
		if(tvMode)
			return
		binding.overlay.isVisible = true
		binding.overlay.animate()
			.alpha(1.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.alpha = 1.0f
				}
			})
		uiVisibilityHandler.removeCallbacks(hideSystemUIRunnable)
		uiVisibilityHandler.postDelayed(hideSystemUIRunnable, HIDE_UI_TIMEOUT_MS)
	}

	private fun hideOverlay()
	{
		binding.overlay.animate()
			.alpha(0.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.isGone = true
				}
			})
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if(hasFocus)
		{
			hideSystemUI()
			if(tvMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
			{
				binding.root.requestFocus()
				binding.root.requestPointerCapture()
			}
		}
		else
			viewModel.input.releaseTouchpad()
	}

	private fun hideSystemUI()
	{
		insetsController.hide(WindowInsetsCompat.Type.systemBars())
	}

	private var dialogContents: DialogContents? = null
	private var dialog: android.app.Dialog? = null
		set(value)
		{
			field = value
			if(value == null)
				dialogContents = null
		}

	private fun stateChanged(state: StreamState)
	{
		binding.progressBar.visibility = if(state == StreamStateConnecting) View.VISIBLE else View.GONE

		when(state)
		{
			is StreamStateQuit ->
			{
				if(dialogContents != StreamQuitDialog)
				{
					if(state.reason.isError)
					{
						dialog?.dismiss()
						val reasonStr = state.reasonString
						val dialog = MaterialAlertDialogBuilder(this)
							.setMessage(getString(R.string.alert_message_session_quit, state.reason.toString())
									+ (if(reasonStr != null) "\n$reasonStr" else ""))
							.setPositiveButton(R.string.action_reconnect) { _, _ ->
								dialog = null
								reconnect()
							}
							.setOnCancelListener {
								dialog = null
								finish()
							}
							.setNegativeButton(R.string.action_quit_session) { _, _ ->
								dialog = null
								finish()
							}
							.create()
							.withGamepadNav()
						dialogContents = StreamQuitDialog
						dialog.show()
					}
					else
						finish()
				}
			}

			is StreamStateCreateError ->
			{
				if(dialogContents != CreateErrorDialog)
				{
					dialog?.dismiss()
					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(getString(R.string.alert_message_session_create_error, state.error.errorCode.toString()))
						.setOnDismissListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ -> }
						.create()
						.withGamepadNav()
					dialogContents = CreateErrorDialog
					dialog.show()
				}
			}

			is StreamStateLoginPinRequest ->
			{
				if(dialogContents != PinRequestDialog)
				{
					dialog?.dismiss()

					val view = layoutInflater.inflate(R.layout.dialog_login_pin, null)
					val pinPicker = view.findViewById<PinPickerView>(R.id.pinPicker)

					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(
							if(state.pinIncorrect)
								R.string.alert_message_login_pin_request_incorrect
							else
								R.string.alert_message_login_pin_request)
						.setView(view)
						.setPositiveButton(R.string.action_login_pin_connect) { _, _ ->
							dialog = null
							viewModel.session.setLoginPin(pinPicker.pin)
						}
						.setOnCancelListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ ->
							dialog = null
							finish()
						}
						.create()
						.withGamepadNav()
					dialogContents = PinRequestDialog
					dialog.show()
					pinPicker.requestFocus()
				}
			}
			else ->{}
		}
	}

	private fun adjustTextureViewAspect(textureView: TextureView)
	{
		val trans = TextureViewTransform(viewModel.session.connectInfo.videoProfile, textureView)
		val resolution = trans.resolutionFor(TransformMode.fromButton(binding.displayModeToggle.checkedButtonId))
		Matrix().also {
			textureView.getTransform(it)
			it.setScale(resolution.width / trans.viewWidth, resolution.height / trans.viewHeight)
			it.postTranslate((trans.viewWidth - resolution.width) * 0.5f, (trans.viewHeight - resolution.height) * 0.5f)
			textureView.setTransform(it)
		}
	}

	private fun adjustSurfaceViewAspect()
	{
		val videoProfile = viewModel.session.connectInfo.videoProfile
		binding.aspectRatioLayout.aspectRatio = videoProfile.width.toFloat() / videoProfile.height.toFloat()
		binding.aspectRatioLayout.mode = TransformMode.fromButton(binding.displayModeToggle.checkedButtonId)
	}

	private fun adjustStreamViewAspect() = adjustSurfaceViewAspect()

	override fun dispatchKeyEvent(event: KeyEvent) = viewModel.input.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
	override fun onGenericMotionEvent(event: MotionEvent) = viewModel.input.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
}

enum class TransformMode
{
	FIT,
	STRETCH,
	ZOOM;

	companion object
	{
		fun fromButton(displayModeButtonId: Int)
			= when (displayModeButtonId)
			{
				R.id.display_mode_stretch_button -> STRETCH
				R.id.display_mode_zoom_button -> ZOOM
				else -> FIT
			}
	}
}

class TextureViewTransform(private val videoProfile: ConnectVideoProfile, private val textureView: TextureView)
{
	private val contentWidth : Float get() = videoProfile.width.toFloat()
	private val contentHeight : Float get() = videoProfile.height.toFloat()
	val viewWidth : Float get() = textureView.width.toFloat()
	val viewHeight : Float get() = textureView.height.toFloat()
	private val contentAspect : Float get() =  contentHeight / contentWidth

	fun resolutionFor(mode: TransformMode): Resolution
		= when(mode)
		{
			TransformMode.STRETCH -> strechedResolution
			TransformMode.ZOOM -> zoomedResolution
			TransformMode.FIT -> normalResolution
		}

	private val strechedResolution get() = Resolution(viewWidth, viewHeight)

	private val zoomedResolution get() =
		if(viewHeight > viewWidth * contentAspect)
		{
			val zoomFactor = viewHeight / contentHeight
			Resolution(contentWidth * zoomFactor, viewHeight)
		}
		else
		{
			val zoomFactor = viewWidth / contentWidth
			Resolution(viewWidth, contentHeight * zoomFactor)
		}

	private val normalResolution get() =
		if(viewHeight > viewWidth * contentAspect)
			Resolution(viewWidth, viewWidth * contentAspect)
		else
			Resolution(viewHeight / contentAspect, viewHeight)
}


data class Resolution(val width: Float, val height: Float)
