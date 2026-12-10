// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.preference.PreferenceManager
import com.metallic.chiaki.R
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

class Preferences(context: Context)
{
	enum class Resolution(val value: String, @StringRes val title: Int, val preset: VideoResolutionPreset)
	{
		RES_360P("360p", R.string.preferences_resolution_title_360p, VideoResolutionPreset.RES_360P),
		RES_540P("540p", R.string.preferences_resolution_title_540p, VideoResolutionPreset.RES_540P),
		RES_720P("720p", R.string.preferences_resolution_title_720p, VideoResolutionPreset.RES_720P),
		RES_1080P("1080p", R.string.preferences_resolution_title_1080p, VideoResolutionPreset.RES_1080P),
	}

	enum class FPS(val value: String, @StringRes val title: Int, val preset: VideoFPSPreset)
	{
		FPS_30("30", R.string.preferences_fps_title_30, VideoFPSPreset.FPS_30),
		FPS_60("60", R.string.preferences_fps_title_60, VideoFPSPreset.FPS_60)
	}

	enum class Codec(val value: String, @StringRes val title: Int, val codec: com.metallic.chiaki.lib.Codec)
	{
		CODEC_H264("h264", R.string.preferences_codec_title_h264, com.metallic.chiaki.lib.Codec.CODEC_H264),
		CODEC_H265("h265", R.string.preferences_codec_title_h265, com.metallic.chiaki.lib.Codec.CODEC_H265)
	}

	companion object
	{
		/** Same range as chiaki-ng desktop (2 to 100 Mbps). */
		const val BITRATE_MIN_KBPS = 2000
		const val BITRATE_MAX_KBPS = 100000
		val resolutionDefault = Resolution.RES_720P
		val resolutionAll = Resolution.values()
		val fpsDefault = FPS.FPS_60
		val fpsAll = FPS.values()
		val codecDefault = Codec.CODEC_H265
		val codecAll = Codec.values()
	}

	private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
	private val sharedPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
		when(key)
		{
			resolutionKey -> _bitrateAutoFlow.value = bitrateAuto
		}
	}.also { sharedPreferences.registerOnSharedPreferenceChangeListener(it) }

	private val resources = context.resources

	/** Fire TV / no touchscreen: touch controls off, phone sensors off, 1080p by default. */
	private val tv = context.isTv

	val controllerMappingKey get() = resources.getString(R.string.preferences_controller_mapping_key)
	var controllerMapping
		get() = Gamepad.Mapping.fromValue(sharedPreferences.getString(controllerMappingKey, Gamepad.Mapping.AUTO.value))
		set(value) { sharedPreferences.edit().putString(controllerMappingKey, value.value).apply() }

	/**
	 * Optimal setup for the owner's hardware: Xiaomi TV Pro 55" 2026 Fire TV (L55MB-FPVEU,
	 * 4K panel, Fire OS 8) + PS5. 1080p is the highest preset Remote Play offers here,
	 * the TV upscales it to 4K. 60 fps + 60 Hz panel mode keep latency lowest.
	 * Bump PROFILE_VERSION to re-apply it once on installed devices after an update.
	 */
	object FireTvProfile
	{
		const val PROFILE_VERSION = 3 // 3: Xiaomi TV Pro 2026 (replaces Fire TV Stick Lite)
		val resolution = Resolution.RES_1080P
		val fps = FPS.FPS_60
		val codec = Codec.CODEC_H265
		const val BITRATE_KBPS = 20000 // 55" 4K panel shows compression; fine on 5 GHz Wi-Fi or Ethernet, lower it from the in-stream menu if it stutters
		val touchpadAlt = Gamepad.TouchpadAlt.CREATE
	}

	private val profileVersionKey = "fire_tv_profile_version"

	fun applyFireTvProfile()
	{
		resolution = FireTvProfile.resolution
		fps = FireTvProfile.fps
		codec = FireTvProfile.codec
		bitrate = FireTvProfile.BITRATE_KBPS
		touchpadAlt = FireTvProfile.touchpadAlt
		lowLatencyEnabled = true
		force60Hz = true
		onScreenControlsEnabled = false
		touchpadOnlyEnabled = false
		motionEnabled = false
		buttonHapticEnabled = false
		sharedPreferences.edit().putInt(profileVersionKey, FireTvProfile.PROFILE_VERSION).apply()
	}

	/** On a TV, apply the profile on first launch and once after each profile change. */
	fun applyFireTvProfileOnce()
	{
		if(tv && sharedPreferences.getInt(profileVersionKey, 0) < FireTvProfile.PROFILE_VERSION)
			applyFireTvProfile()
	}

	val lowLatencyKey get() = resources.getString(R.string.preferences_low_latency_key)
	var lowLatencyEnabled
		get() = sharedPreferences.getBoolean(lowLatencyKey, true)
		set(value) { sharedPreferences.edit().putBoolean(lowLatencyKey, value).apply() }

	val force60HzKey get() = resources.getString(R.string.preferences_force_60hz_key)
	var force60Hz
		get() = sharedPreferences.getBoolean(force60HzKey, tv)
		set(value) { sharedPreferences.edit().putBoolean(force60HzKey, value).apply() }

	val statsOverlayKey get() = resources.getString(R.string.preferences_stats_overlay_key)
	var statsOverlay
		get() = sharedPreferences.getBoolean(statsOverlayKey, false)
		set(value) { sharedPreferences.edit().putBoolean(statsOverlayKey, value).apply() }

	val touchpadAltKey get() = resources.getString(R.string.preferences_touchpad_alt_key)
	var touchpadAlt
		get() = Gamepad.TouchpadAlt.fromValue(sharedPreferences.getString(touchpadAltKey,
			(if(tv) FireTvProfile.touchpadAlt else Gamepad.TouchpadAlt.NONE).value))
		set(value) { sharedPreferences.edit().putString(touchpadAltKey, value.value).apply() }

	val discoveryEnabledKey get() = resources.getString(R.string.preferences_discovery_enabled_key)
	var discoveryEnabled
		get() = sharedPreferences.getBoolean(discoveryEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(discoveryEnabledKey, value).apply() }

	val onScreenControlsEnabledKey get() = resources.getString(R.string.preferences_on_screen_controls_enabled_key)
	var onScreenControlsEnabled
		get() = sharedPreferences.getBoolean(onScreenControlsEnabledKey, !tv)
		set(value) { sharedPreferences.edit().putBoolean(onScreenControlsEnabledKey, value).apply() }

	val touchpadOnlyEnabledKey get() = resources.getString(R.string.preferences_touchpad_only_enabled_key)
	var touchpadOnlyEnabled
		get() = sharedPreferences.getBoolean(touchpadOnlyEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(touchpadOnlyEnabledKey, value).apply() }

	val rumbleEnabledKey get() = resources.getString(R.string.preferences_rumble_enabled_key)
	var rumbleEnabled
		get() = sharedPreferences.getBoolean(rumbleEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(rumbleEnabledKey, value).apply() }

	val motionEnabledKey get() = resources.getString(R.string.preferences_motion_enabled_key)
	var motionEnabled
		get() = sharedPreferences.getBoolean(motionEnabledKey, !tv)
		set(value) { sharedPreferences.edit().putBoolean(motionEnabledKey, value).apply() }

	val buttonHapticEnabledKey get() = resources.getString(R.string.preferences_button_haptic_enabled_key)
	var buttonHapticEnabled
		get() = sharedPreferences.getBoolean(buttonHapticEnabledKey, !tv)
		set(value) { sharedPreferences.edit().putBoolean(buttonHapticEnabledKey, value).apply() }

	val logVerboseKey get() = resources.getString(R.string.preferences_log_verbose_key)
	var logVerbose
		get() = sharedPreferences.getBoolean(logVerboseKey, false)
		set(value) { sharedPreferences.edit().putBoolean(logVerboseKey, value).apply() }

	val swapCrossMoonKey get() = resources.getString(R.string.preferences_swap_cross_moon_key)
	var swapCrossMoon
		get() = sharedPreferences.getBoolean(swapCrossMoonKey, false)
		set(value) { sharedPreferences.edit().putBoolean(swapCrossMoonKey, value).apply() }

	val resolutionKey get() = resources.getString(R.string.preferences_resolution_key)
	var resolution
		get() = sharedPreferences.getString(resolutionKey, (if(tv) Resolution.RES_1080P else resolutionDefault).value)?.let { value ->
			Resolution.values().firstOrNull { it.value == value }
		} ?: (if(tv) Resolution.RES_1080P else resolutionDefault)
		set(value) { sharedPreferences.edit().putString(resolutionKey, value.value).apply() }

	val fpsKey get() = resources.getString(R.string.preferences_fps_key)
	var fps
		get() = sharedPreferences.getString(fpsKey, fpsDefault.value)?.let { value ->
			FPS.values().firstOrNull { it.value == value }
		}  ?: fpsDefault
		set(value) { sharedPreferences.edit().putString(fpsKey, value.value).apply() }

	fun validateBitrate(bitrate: Int) = max(BITRATE_MIN_KBPS, min(BITRATE_MAX_KBPS, bitrate))
	val bitrateKey get() = resources.getString(R.string.preferences_bitrate_key)
	var bitrate
		get() = sharedPreferences.getInt(bitrateKey, 0).let { if(it == 0) null else validateBitrate(it) }
		set(value) { sharedPreferences.edit().putInt(bitrateKey, if(value != null) validateBitrate(value) else 0).apply() }
	val bitrateAuto get() = videoProfileDefaultBitrate.bitrate
	private val _bitrateAutoFlow by lazy { MutableStateFlow(bitrateAuto) }
	val bitrateAutoFlow: StateFlow<Int> get() = _bitrateAutoFlow.asStateFlow()

	val codecKey get() = resources.getString(R.string.preferences_codec_key)
	var codec
		get() = sharedPreferences.getString(codecKey, codecDefault.value)?.let { value ->
			Codec.values().firstOrNull { it.value == value }
		}  ?: codecDefault
		set(value) { sharedPreferences.edit().putString(codecKey, value.value).apply() }

	private val videoProfileDefaultBitrate get() = ConnectVideoProfile.preset(resolution.preset, fps.preset, codec.codec)
	val videoProfile get() = videoProfileDefaultBitrate.let {
		val bitrate = bitrate
		if(bitrate == null)
			it
		else
			it.copy(bitrate = bitrate)
	}
}