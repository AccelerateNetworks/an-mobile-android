/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.ui.main.settings.viewmodel

import android.media.RingtoneManager
import android.net.Uri
import android.os.Vibrator
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import androidx.lifecycle.MutableLiveData
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.R
import org.linphone.contacts.ContactLoader.Companion.NATIVE_ADDRESS_BOOK_FRIEND_LIST
import org.linphone.core.AudioDevice
import org.linphone.core.Conference
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.EcCalibratorStatus
import org.linphone.core.Factory
import org.linphone.core.FriendList
import org.linphone.core.MediaEncryption
import org.linphone.core.Tunnel
import org.linphone.core.TunnelModeChoice
import org.linphone.core.TunnelModeChoiceStore
import org.linphone.core.TunnelMultipathPolicy
import org.linphone.core.VFS
import org.linphone.core.relay.RelayController
import org.linphone.core.tools.Log
import org.linphone.ui.GenericViewModel
import org.linphone.ui.main.settings.model.CardDavLdapModel
import org.linphone.ui.main.settings.model.CodecModel
import org.linphone.ui.main.settings.ringpriority.RingPriorityDevice
import org.linphone.utils.AppUtils
import org.linphone.utils.AudioGainConfig
import org.linphone.utils.Event
import org.linphone.utils.LinphoneUtils
import org.linphone.utils.LogUploadReference
import org.linphone.utils.ProvisioningUrl

class SettingsViewModel
    @UiThread
    constructor() : GenericViewModel() {
    companion object {
        private const val TAG = "[Settings ViewModel]"

        // Our tunnel server's Auto mode probe port (an-tunnel on flexisip.prod)
        private const val DEFAULT_TUNNEL_MIRROR_PORT = 20000
        private const val DEFAULT_TUNNEL_MIRROR_DELAY_MS = 1000
    }

    val expandSecurity = MutableLiveData<Boolean>()
    val expandCalls = MutableLiveData<Boolean>()
    val expandConversations = MutableLiveData<Boolean>()
    val expandContacts = MutableLiveData<Boolean>()
    val expandMeetings = MutableLiveData<Boolean>()
    val expandNetwork = MutableLiveData<Boolean>()
    val expandUserInterface = MutableLiveData<Boolean>()
    val expandTunnel = MutableLiveData<Boolean>()
    val isTunnelAvailable = MutableLiveData<Boolean>()

    val recreateActivityEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val keepAliveServiceSettingChangedEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    // Security settings
    val isVfsEnabled = MutableLiveData<Boolean>()

    val isUiSecureModeEnabled = MutableLiveData<Boolean>()

    // Calls settings
    val echoCancellerEnabled = MutableLiveData<Boolean>()
    val calibratedEchoCancellerValue = MutableLiveData<String>()

    val adaptiveRateControlEnabled = MutableLiveData<Boolean>()

    val videoFecEnabled = MutableLiveData<Boolean>()

    val micGainProgress = MutableLiveData<Int>()
    val micGainLabel = MutableLiveData<String>()
    val playbackGainProgress = MutableLiveData<Int>()
    val playbackGainLabel = MutableLiveData<String>()

    val isVibrationAvailable = MutableLiveData<Boolean>()
    val doNotDisturb = MutableLiveData<Boolean>()

    // "Ring first on" shows only when provisioning gave this device the ring priority API
    val ringPriorityAvailable = MutableLiveData<Boolean>()
    val vibrateDuringIncomingCall = MutableLiveData<Boolean>()

    val autoRecordCalls = MutableLiveData<Boolean>()

    val enableVuMeters = MutableLiveData<Boolean>()

    val showRingtonePickerEvent = MutableLiveData<Event<Uri?>>()

    // Conversations settings
    val showConversationsSettings = MutableLiveData<Boolean>()

    val autoDownloadEnabled = MutableLiveData<Boolean>()

    val autoExportMediaToNativeGallery = MutableLiveData<Boolean>()

    val markAsReadWhenDismissingNotification = MutableLiveData<Boolean>()

    val hideMessageContentInNotification = MutableLiveData<Boolean>()

    // Contacts settings
    val showContactsSettings = MutableLiveData<Boolean>()

    val sortContactsBy = MutableLiveData<Int>()
    val sortContactsByNames = arrayListOf(
        AppUtils.getString(R.string.contact_editor_first_name),
        AppUtils.getString(R.string.contact_editor_last_name),
    )
    val sortContactsByValues = arrayListOf(0, 1)

    val editNativeContactsInLinphone = MutableLiveData<Boolean>()
    val hideEmptyContacts = MutableLiveData<Boolean>()

    val ldapAvailable = MutableLiveData<Boolean>()
    val ldapServers = MutableLiveData<List<CardDavLdapModel>>()

    val cardDavFriendsLists = MutableLiveData<List<CardDavLdapModel>>()

    val presenceSubscribe = MutableLiveData<Boolean>()

    val addLdapServerEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }
    val editLdapServerEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    val addCardDavServerEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val editCardDavServerEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    // Meetings settings
    val showMeetingsSettings = MutableLiveData<Boolean>()

    val showPastMeetings = MutableLiveData<Boolean>()
    val forceRefreshMeetingsListEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData<Event<Boolean>>()
    }

    val defaultLayout = MutableLiveData<Int>()
    val availableLayoutsNames = arrayListOf(
        AppUtils.getString(R.string.settings_meetings_layout_active_speaker_label),
        AppUtils.getString(R.string.settings_meetings_layout_mosaic_label)
    )
    val availableLayoutsValues = arrayListOf(
        Conference.Layout.ActiveSpeaker.toInt(),
        Conference.Layout.Grid.toInt()
    )

    // Network settings
    val useWifiOnly = MutableLiveData<Boolean>()
    val allowIpv6 = MutableLiveData<Boolean>()

    // "Share my connection with my computer": only with a relay key, on Android 10+
    val relayAvailable = MutableLiveData<Boolean>()
    val relayShare = MutableLiveData<Boolean>()
    val requestRelayPermissionsEvent = MutableLiveData<Event<Boolean>>()

    // User Interface settings
    val autoShowDialpad = MutableLiveData<Boolean>()

    val showThemeSelector = MutableLiveData<Boolean>()
    val theme = MutableLiveData<Int>()
    val availableThemesNames = arrayListOf(
        AppUtils.getString(R.string.settings_user_interface_auto_theme_label),
        AppUtils.getString(R.string.settings_user_interface_light_theme_label),
        AppUtils.getString(R.string.settings_user_interface_dark_theme_label)
    )
    val availableThemesValues = arrayListOf(-1, 0, 1)

    val showColorSelector = MutableLiveData<Boolean>()
    val color = MutableLiveData<String>()
    val availableColorsNames = arrayListOf(
        AppUtils.getString(R.string.orange),
        AppUtils.getString(R.string.terracotta),
        AppUtils.getString(R.string.lavender),
        AppUtils.getString(R.string.honey),
        AppUtils.getString(R.string.burgundy),
        AppUtils.getString(R.string.mint),
        AppUtils.getString(R.string.coral),
        AppUtils.getString(R.string.plum),
        AppUtils.getString(R.string.titanium),
        AppUtils.getString(R.string.mineral_blue),
    )
    val availableColorsValues = arrayListOf(
        "orange",
        "terracotta",
        "lavender",
        "honey",
        "burgundy",
        "mint",
        "coral",
        "plum",
        "titanium",
        "mineral_blue"
    )

    // Tunnel settings
    val tunnelMainHost = MutableLiveData<String>()
    val tunnelMainPort = MutableLiveData<String>()
    val tunnelDualMode = MutableLiveData<Boolean>()
    val tunnelDualHost = MutableLiveData<String>()
    val tunnelDualPort = MutableLiveData<String>()
    val tunnelModeIndex = MutableLiveData<Int>()

    // an-tunnel multipath: [tunnel] an_multipath, index into these lists
    val tunnelMultipathIndex = MutableLiveData<Int>()
    val tunnelMultipathValues = ArrayList(TunnelMultipathPolicy.VALUES)

    // Tunnel mode index read from the Core, null until setupTunnel() read it
    @Volatile
    private var tunnelModeStored: Int? = null

    // Index stored in the config, null until setupTunnel() read it
    @Volatile
    private var tunnelMultipathStored: Int? = null
    val tunnelMultipathLabels = arrayListOf(
        AppUtils.getString(R.string.settings_tunnel_multipath_off_label),
        AppUtils.getString(R.string.settings_tunnel_multipath_standby_label),
        AppUtils.getString(R.string.settings_tunnel_multipath_duplicate_label)
    )
    val tunnelModeLabels = arrayListOf(
        AppUtils.getString(R.string.settings_tunnel_mode_disabled_label),
        AppUtils.getString(R.string.settings_tunnel_mode_always_label),
        AppUtils.getString(R.string.settings_tunnel_mode_auto_label)
    )

    // Advanced settings
    val showAdvancedSettings = MutableLiveData<Boolean>()

    val sendLogsToCrashlytics = MutableLiveData<Boolean>()
    val isCrashlyticsAvailable = MutableLiveData<Boolean>()
    val startAtBoot = MutableLiveData<Boolean>()
    val keepAliveThirdPartyAccountsService = MutableLiveData<Boolean>()
    val autoLogUploadAvailable = MutableLiveData<Boolean>()
    val autoLogUpload = MutableLiveData<Boolean>()

    val callAssist = MutableLiveData<Boolean>()

    // AN: [ui] show_sip_details, "Show SIP addresses and call details"
    val showSipDetails = MutableLiveData<Boolean>()
    val useSmffForCallRecording = MutableLiveData<Boolean>()

    val deviceName = MutableLiveData<String>()
    val remoteProvisioningUrl = MutableLiveData<String>()

    val mediaEncryptionIndex = MutableLiveData<Int>()
    val mediaEncryptionLabels = arrayListOf<String>()
    private val mediaEncryptionValues = arrayListOf<MediaEncryption>()
    val mediaEncryptionMandatory = MutableLiveData<Boolean>()
    val rfc2833Dtmf = MutableLiveData<Boolean>()
    val sipInfoDtmf = MutableLiveData<Boolean>()
    val useProximitySensor = MutableLiveData<Boolean>()
    val acceptEarlyMedia = MutableLiveData<Boolean>()
    val ringDuringEarlyMedia = MutableLiveData<Boolean>()
    val allowOutgoingEarlyMedia = MutableLiveData<Boolean>()
    val autoAnswerIncomingCalls = MutableLiveData<Boolean>()
    val autoAnswerIncomingCallsDelay = MutableLiveData<Int>()
    val autoAnswerIncomingCallsWithVideoDirectionSendReceive = MutableLiveData<Boolean>()

    val expandAudioDevices = MutableLiveData<Boolean>()
    val inputAudioDeviceIndex = MutableLiveData<Int>()
    val inputAudioDeviceLabels = arrayListOf<String>()
    private val inputAudioDeviceValues = arrayListOf<AudioDevice>()
    val outputAudioDeviceIndex = MutableLiveData<Int>()
    val outputAudioDeviceLabels = arrayListOf<String>()
    private val outputAudioDeviceValues = arrayListOf<AudioDevice>()

    val expandAudioCodecs = MutableLiveData<Boolean>()
    val audioCodecs = MutableLiveData<List<CodecModel>>()

    val expandVideoCodecs = MutableLiveData<Boolean>()
    val videoCodecs = MutableLiveData<List<CodecModel>>()

    val expandEarlyMedia = MutableLiveData<Boolean>()
    val expandAutoAnswer = MutableLiveData<Boolean>()

    // Developer settings
    val showDeveloperSettings = MutableLiveData<Boolean>()

    val logcat = MutableLiveData<Boolean>()
    val fileSharingServerUrl = MutableLiveData<String>()
    val logsSharingServerUrl = MutableLiveData<String>()

    // What the two fields above showed, null until loaded
    @Volatile
    private var shownFileSharingServerUrl: String? = null

    @Volatile
    private var shownLogsSharingServerUrl: String? = null
    val createEndToEndEncryptedConferences = MutableLiveData<Boolean>()
    val advancedCallStatsEnabled = MutableLiveData<Boolean>()
    val telecomManagerDisabled = MutableLiveData<Boolean>()
    val pushCompatibleDomainsList = MutableLiveData<String>()

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onAudioDevicesListUpdated(core: Core) {
            Log.i(
                "$TAG Audio devices list has changed, update available input/output audio devices list"
            )
            setupAudioDevices()
        }

        @WorkerThread
        override fun onEcCalibrationResult(core: Core, status: EcCalibratorStatus, delayMs: Int) {
            if (status == EcCalibratorStatus.InProgress) return
            echoCancellerCalibrationFinished(status, delayMs)
        }
    }

    init {
        coreContext.postOnCoreThread { core ->
            core.addListener(coreListener)

            ringPriorityAvailable.postValue(RingPriorityDevice.api(core.config) != null)
            isTunnelAvailable.postValue(core.tunnelAvailable())
            isCrashlyticsAvailable.postValue(coreContext.isCrashlyticsAvailable())

            showConversationsSettings.postValue(!corePreferences.disableChat)
            showMeetingsSettings.postValue(!corePreferences.disableMeetings)
            ldapAvailable.postValue(core.ldapAvailable())
            showThemeSelector.postValue(corePreferences.darkModeAllowed)
            showColorSelector.postValue(corePreferences.changeMainColorAllowed)
            showAdvancedSettings.postValue(!corePreferences.hideAdvancedSettings)
            showDeveloperSettings.postValue(corePreferences.showDeveloperSettings)
        }
        showContactsSettings.value = true

        expandSecurity.value = false
        expandCalls.value = false
        expandConversations.value = false
        expandContacts.value = false
        expandMeetings.value = false
        expandNetwork.value = false
        expandUserInterface.value = false
        expandTunnel.value = false
        expandAudioDevices.value = false
        expandAudioCodecs.value = false
        expandVideoCodecs.value = false
        expandEarlyMedia.value = false
        expandAutoAnswer.value = false

        val vfsEnabled = VFS.isEnabled(coreContext.context)
        isVfsEnabled.value = vfsEnabled

        val vibrator = coreContext.context.getSystemService(Vibrator::class.java)
        isVibrationAvailable.value = vibrator.hasVibrator()
        if (isVibrationAvailable.value == false) {
            Log.w("$TAG Device doesn't seem to have a vibrator, hiding related setting")
        }

        coreContext.postOnCoreThread { core ->
            isUiSecureModeEnabled.postValue(corePreferences.enableSecureMode)

            echoCancellerEnabled.postValue(core.isEchoCancellationEnabled)
            val delay = core.echoCancellationCalibration
            if (delay > 0) {
                val label = AppUtils.getString(
                    R.string.settings_calls_calibrate_echo_canceller_done
                ).format(
                    delay
                )
                calibratedEchoCancellerValue.postValue(label)
            } else if (delay == 0) {
                calibratedEchoCancellerValue.postValue(
                    AppUtils.getString(
                        R.string.settings_calls_calibrate_echo_canceller_done_no_echo
                    )
                )
            }

            adaptiveRateControlEnabled.postValue(core.isAdaptiveRateControlEnabled)

            videoFecEnabled.postValue(core.isFecEnabled)
            val initialMicDb = AudioGainConfig.clampGainDb(core.micGainDb)
            micGainProgress.postValue(AudioGainConfig.dbToSliderProgress(initialMicDb))
            micGainLabel.postValue(AudioGainConfig.formatGainDb(initialMicDb))
            val initialPlaybackDb = AudioGainConfig.clampGainDb(core.playbackGainDb)
            playbackGainProgress.postValue(AudioGainConfig.dbToSliderProgress(initialPlaybackDb))
            playbackGainLabel.postValue(AudioGainConfig.formatGainDb(initialPlaybackDb))
            doNotDisturb.postValue(corePreferences.doNotDisturb)
            vibrateDuringIncomingCall.postValue(core.isVibrationOnIncomingCallEnabled)
            autoRecordCalls.postValue(corePreferences.automaticallyStartCallRecording)
            useSmffForCallRecording.postValue(corePreferences.callRecordingUseSmffFormat)

            useWifiOnly.postValue(core.isWifiOnlyEnabled)
            allowIpv6.postValue(core.isIpv6Enabled)
            relayAvailable.postValue(RelayController.available(core.config))
            relayShare.postValue(
                core.config.getBool(RelayController.SECTION, RelayController.SHARE, false) &&
                    RelayController.hasPermissions(coreContext.context)
            )

            autoDownloadEnabled.postValue(core.maxSizeForAutoDownloadIncomingFiles == 0)
            autoExportMediaToNativeGallery.postValue(corePreferences.makePublicMediaFilesDownloaded && !vfsEnabled)
            markAsReadWhenDismissingNotification.postValue(
                corePreferences.markConversationAsReadWhenDismissingMessageNotification
            )
            hideMessageContentInNotification.postValue(!corePreferences.showChatMessageContentInNotification)

            sortContactsBy.postValue(if (corePreferences.sortContactsByFirstName) 0 else 1)
            editNativeContactsInLinphone.postValue(corePreferences.editNativeContactsInLinphone)
            hideEmptyContacts.postValue(corePreferences.hideContactsWithoutPhoneNumberOrSipAddress)
            presenceSubscribe.postValue(corePreferences.presenceSubscriptions)

            showPastMeetings.postValue(corePreferences.showPastMeetings)
            defaultLayout.postValue(core.defaultConferenceLayout.toInt())

            autoShowDialpad.postValue(corePreferences.automaticallyShowDialpad)
            theme.postValue(corePreferences.darkMode)
            color.postValue(corePreferences.themeMainColor)

            if (core.tunnelAvailable()) {
                setupTunnel()
            }

            sendLogsToCrashlytics.postValue(corePreferences.sendLogsToCrashlytics)
            startAtBoot.postValue(corePreferences.autoStart)
            keepAliveThirdPartyAccountsService.postValue(corePreferences.keepServiceAlive)
            // Only shown when provisioning turned automatic log upload on
            autoLogUploadAvailable.postValue(core.config.getBool("app", "auto_log_upload", false))
            autoLogUpload.postValue(!corePreferences.autoLogUploadUserDisabled)
            callAssist.postValue(corePreferences.callAssist)
            showSipDetails.postValue(corePreferences.showSipDetails)

            deviceName.postValue(corePreferences.deviceName)
            remoteProvisioningUrl.postValue(core.provisioningUri)

            rfc2833Dtmf.postValue(core.useRfc2833ForDtmf)
            sipInfoDtmf.postValue(core.useInfoForDtmf)
            useProximitySensor.postValue(corePreferences.useProximitySensor)

            acceptEarlyMedia.postValue(corePreferences.acceptEarlyMedia)
            ringDuringEarlyMedia.postValue(core.ringDuringIncomingEarlyMedia)
            allowOutgoingEarlyMedia.postValue(corePreferences.allowOutgoingEarlyMedia)
            autoAnswerIncomingCalls.postValue(corePreferences.autoAnswerEnabled)
            autoAnswerIncomingCallsDelay.postValue(corePreferences.autoAnswerDelay)
            autoAnswerIncomingCallsWithVideoDirectionSendReceive.postValue(corePreferences.autoAnswerVideoCallsWithVideoDirectionSendReceive)

            setupMediaEncryption()
            setupAudioDevices()
            setupCodecs()

            logcat.postValue(corePreferences.printLogsInLogcat)
            // Shown without their query (it holds access tokens); saved again only if edited
            val shownFileSharing = LogUploadReference.redact(core.fileTransferServer)
            val shownLogsSharing = LogUploadReference.redact(core.logCollectionUploadServerUrl)
            shownFileSharingServerUrl = shownFileSharing
            shownLogsSharingServerUrl = shownLogsSharing
            fileSharingServerUrl.postValue(shownFileSharing)
            logsSharingServerUrl.postValue(shownLogsSharing)
            createEndToEndEncryptedConferences.postValue(corePreferences.createEndToEndEncryptedMeetingsAndGroupCalls)
            enableVuMeters.postValue(corePreferences.showMicrophoneAndSpeakerVuMeters)
            advancedCallStatsEnabled.postValue(corePreferences.showAdvancedCallStats)
            telecomManagerDisabled.postValue(!corePreferences.useTelecomManager)

            val domainsListBuilder = StringBuilder()
            val domainsArray = corePreferences.pushNotificationCompatibleDomains
            for (item in domainsArray) {
                domainsListBuilder.append(item)
                domainsListBuilder.append(",")
            }
            if (domainsListBuilder.isNotEmpty()) {
                domainsListBuilder.deleteAt(domainsListBuilder.length - 1) // Remove last ','
            }
            val domainsList = domainsListBuilder.toString()
            Log.d("$TAG Computed push compatible domains list is [$domainsList]")
            pushCompatibleDomainsList.postValue(domainsList)
        }
    }

    override fun onCleared() {
        coreContext.postOnCoreThread { core ->
            core.removeListener(coreListener)
        }

        super.onCleared()
    }

    @UiThread
    fun toggleSecurityExpand() {
        expandSecurity.value = expandSecurity.value == false
    }

    @UiThread
    fun enableVfs() {
        Log.i("$TAG Enabling VFS")
        if (VFS.enable(coreContext.context)) {
            val enabled = VFS.isEnabled(coreContext.context)
            isVfsEnabled.postValue(enabled)
            if (enabled) {
                Log.i("$TAG VFS has been enabled")
                showGreenToast(R.string.settings_security_enable_vfs_success_toast, R.drawable.lock_key)
            }
        } else {
            Log.e("$TAG Failed to enable VFS!")
            isVfsEnabled.postValue(false)
            showRedToast(R.string.settings_security_enable_vfs_failure_toast, R.drawable.warning_circle)
        }
    }

    @UiThread
    fun toggleUiSecureMode() {
        val newValue = isUiSecureModeEnabled.value == false
        coreContext.postOnCoreThread {
            corePreferences.enableSecureMode = newValue
            recreateActivityEvent.postValue(Event(true))
            isUiSecureModeEnabled.postValue(newValue)
        }
    }

    @UiThread
    fun toggleCallsExpand() {
        expandCalls.value = expandCalls.value == false
    }

    @UiThread
    fun toggleEchoCanceller() {
        val newValue = echoCancellerEnabled.value == false
        coreContext.postOnCoreThread { core ->
            core.isEchoCancellationEnabled = newValue
            echoCancellerEnabled.postValue(newValue)
        }
    }

    @UiThread
    fun calibrateEchoCanceller() {
        coreContext.postOnCoreThread { core ->
            Log.i("$TAG Starting echo canceller calibration")
            core.startEchoCancellerCalibration()
            calibratedEchoCancellerValue.postValue(
                AppUtils.getString(R.string.settings_calls_calibrate_echo_canceller_in_progress)
            )
        }
    }

    @UiThread
    fun toggleAdaptiveRateControl() {
        val newValue = adaptiveRateControlEnabled.value == false
        coreContext.postOnCoreThread { core ->
            core.isAdaptiveRateControlEnabled = newValue
            adaptiveRateControlEnabled.postValue(newValue)
        }
    }

    @UiThread
    fun toggleEnableVideoFec() {
        val newValue = videoFecEnabled.value == false
        coreContext.postOnCoreThread { core ->
            core.isFecEnabled = newValue
            videoFecEnabled.postValue(core.isFecEnabled)
        }
    }

    @UiThread
    fun setMicGainFromProgress(progress: Int) {
        val clampedDb = AudioGainConfig.sliderProgressToDb(progress)
        micGainProgress.value = AudioGainConfig.dbToSliderProgress(clampedDb)
        micGainLabel.value = AudioGainConfig.formatGainDb(clampedDb)
        coreContext.postOnCoreThread { core ->
            core.micGainDb = clampedDb
            Log.i("$TAG Updated microphone gain to [$clampedDb dB]")
        }
    }

    @UiThread
    fun setPlaybackGainFromProgress(progress: Int) {
        val clampedDb = AudioGainConfig.sliderProgressToDb(progress)
        playbackGainProgress.value = AudioGainConfig.dbToSliderProgress(clampedDb)
        playbackGainLabel.value = AudioGainConfig.formatGainDb(clampedDb)
        coreContext.postOnCoreThread { core ->
            core.playbackGainDb = clampedDb
            Log.i("$TAG Updated speaker gain to [$clampedDb dB]")
        }
    }

    @UiThread
    fun resetAudioGainsToDefaults() {
        val defaultMic = AudioGainConfig.DEFAULT_MIC_GAIN_DB
        val defaultSpeaker = AudioGainConfig.DEFAULT_SPEAKER_GAIN_DB
        micGainProgress.value = AudioGainConfig.dbToSliderProgress(defaultMic)
        micGainLabel.value = AudioGainConfig.formatGainDb(defaultMic)
        playbackGainProgress.value = AudioGainConfig.dbToSliderProgress(defaultSpeaker)
        playbackGainLabel.value = AudioGainConfig.formatGainDb(defaultSpeaker)
        coreContext.postOnCoreThread { core ->
            core.micGainDb = defaultMic
            core.playbackGainDb = defaultSpeaker
            Log.i("$TAG Reset audio gains to defaults (mic=[$defaultMic dB], speaker=[$defaultSpeaker dB])")
        }
    }

    @UiThread
    fun toggleUseSmffForCallRecording() {
        val newValue = useSmffForCallRecording.value == false
        coreContext.postOnCoreThread { core ->
            corePreferences.callRecordingUseSmffFormat = newValue
            useSmffForCallRecording.postValue(newValue)
        }
    }

    @UiThread
    fun toggleDoNotDisturb() {
        val newValue = doNotDisturb.value == false
        coreContext.postOnCoreThread {
            corePreferences.doNotDisturb = newValue
            doNotDisturb.postValue(newValue)
        }
    }

    @UiThread
    fun toggleVibrateOnIncomingCalls() {
        val newValue = vibrateDuringIncomingCall.value == false
        coreContext.postOnCoreThread { core ->
            core.isVibrationOnIncomingCallEnabled = newValue
            vibrateDuringIncomingCall.postValue(newValue)
        }
    }

    @UiThread
    fun toggleAutoRecordCall() {
        val newValue = autoRecordCalls.value == false
        coreContext.postOnCoreThread {
            corePreferences.automaticallyStartCallRecording = newValue
            autoRecordCalls.postValue(newValue)
        }
    }

    @UiThread
    fun changeRingtone() {
        coreContext.postOnCoreThread { core ->
            try {
                val defaultDeviceRingtone = RingtoneManager.getActualDefaultRingtoneUri(
                    coreContext.context,
                    RingtoneManager.TYPE_RINGTONE
                )
                val coreRingtone = core.ring?.toUri()
                Log.i("$TAG Currently set ringtone in Core is [$coreRingtone], device default ringtone is [$defaultDeviceRingtone]")
                val currentRingtone = coreRingtone ?: defaultDeviceRingtone
                showRingtonePickerEvent.postValue(Event(currentRingtone))
            } catch (e: Exception) {
                Log.e("$TAG Failed to get current ringtone, opening picker anyway: $e")
                showRingtonePickerEvent.postValue(Event(null))
            }
        }
    }

    @UiThread
    fun setRingtoneUri(ringtone: Uri) {
        coreContext.postOnCoreThread { core ->
            core.ring = ringtone.toString()
            Log.i("$TAG Newly set ringtone is [${core.ring}]")
        }
    }

    @UiThread
    fun toggleConversationsExpand() {
        expandConversations.value = expandConversations.value == false
    }

    @UiThread
    fun toggleAutoDownload() {
        val newValue = autoDownloadEnabled.value == false
        coreContext.postOnCoreThread { core ->
            core.maxSizeForAutoDownloadIncomingFiles = if (newValue) 0 else -1
            autoDownloadEnabled.postValue(newValue)
        }
    }

    @UiThread
    fun toggleAutoExportMediaFilesToNativeGallery() {
        val newValue = autoExportMediaToNativeGallery.value == false
        coreContext.postOnCoreThread { core ->
            corePreferences.makePublicMediaFilesDownloaded = newValue
            autoExportMediaToNativeGallery.postValue(newValue)
        }
    }

    @UiThread
    fun toggleMarkConversationAsReadWhenDismissingNotification() {
        val newValue = markAsReadWhenDismissingNotification.value == false
        coreContext.postOnCoreThread {
            corePreferences.markConversationAsReadWhenDismissingMessageNotification = newValue
            markAsReadWhenDismissingNotification.postValue(newValue)
        }
    }

    @UiThread
    fun toggleHideMessageContentInNotification() {
        val newValue = hideMessageContentInNotification.value == false
        coreContext.postOnCoreThread {
            corePreferences.showChatMessageContentInNotification = !newValue
            hideMessageContentInNotification.postValue(newValue)
        }
    }

    @UiThread
    fun toggleContactsExpand() {
        expandContacts.value = expandContacts.value == false
    }

    @UiThread
    fun setContactSorting(sortingValue: Int) {
        coreContext.postOnCoreThread { core ->
            corePreferences.sortContactsByFirstName = sortingValue == 0
        }
    }

    @UiThread
    fun toggleEditNativeContactsInLinphone() {
        val newValue = editNativeContactsInLinphone.value == false
        coreContext.postOnCoreThread {
            corePreferences.editNativeContactsInLinphone = newValue
            editNativeContactsInLinphone.postValue(newValue)
        }
    }

    @UiThread
    fun toggleHideEmptyContacts() {
        val newValue = hideEmptyContacts.value == false
        coreContext.postOnCoreThread {
            corePreferences.hideContactsWithoutPhoneNumberOrSipAddress = newValue
            hideEmptyContacts.postValue(newValue)
        }
    }

    @UiThread
    fun addLdapServer() {
        addLdapServerEvent.value = Event(true)
    }

    @UiThread
    fun reloadLdapServers() {
        coreContext.postOnCoreThread { core ->
            val list = arrayListOf<CardDavLdapModel>()

            for (ldap in core.ldapList) {
                val label = ldap.params.server
                if (label.isNotEmpty()) {
                    list.add(
                        CardDavLdapModel(label) {
                            editLdapServerEvent.postValue(Event(label))
                        }
                    )
                }
            }

            ldapServers.postValue(list)
        }
    }

    @UiThread
    fun addCardDavServer() {
        addCardDavServerEvent.value = Event(true)
    }

    @UiThread
    fun reloadConfiguredCardDavServers() {
        coreContext.postOnCoreThread { core ->
            val list = arrayListOf<CardDavLdapModel>()

            for (friendList in core.friendsLists) {
                if (friendList.type == FriendList.Type.CardDAV) {
                    val label = friendList.displayName ?: friendList.uri ?: ""
                    if (label.isNotEmpty()) {
                        list.add(
                            CardDavLdapModel(label) {
                                editCardDavServerEvent.postValue(Event(label))
                            }
                        )
                    }
                }
            }

            cardDavFriendsLists.postValue(list)
        }
    }

    @UiThread
    fun togglePresenceSubscribe() {
        val newValue = presenceSubscribe.value == false
        coreContext.postOnCoreThread { core ->
            // not core.isFriendListSubscriptionEnabled: the app keeps the SDK's switch off (see ContactsManager)
            corePreferences.presenceSubscriptions = newValue
            coreContext.contactsManager.applyPresenceSubscriptions(core, "presence switch changed")
            presenceSubscribe.postValue(newValue)
        }
    }

    @UiThread
    fun toggleMeetingsExpand() {
        expandMeetings.value = expandMeetings.value == false
    }

    @UiThread
    fun toggleShowPastMeetings() {
        val newValue = showPastMeetings.value == false
        coreContext.postOnCoreThread {
            corePreferences.showPastMeetings = newValue
            showPastMeetings.postValue(newValue)
            forceRefreshMeetingsListEvent.postValue(Event(true))
        }
    }

    @UiThread
    fun setDefaultLayout(layoutValue: Int) {
        coreContext.postOnCoreThread { core ->
            val newDefaultLayout = Conference.Layout.fromInt(layoutValue)
            core.defaultConferenceLayout = newDefaultLayout
            Log.i("$TAG Default meeting layout [$newDefaultLayout] saved")
            defaultLayout.postValue(layoutValue)
        }
    }

    @UiThread
    fun toggleNetworkExpand() {
        expandNetwork.value = expandNetwork.value == false
    }

    @UiThread
    fun toggleUseWifiOnly() {
        val newValue = useWifiOnly.value == false
        coreContext.postOnCoreThread { core ->
            core.isWifiOnlyEnabled = newValue
            coreContext.networkMonitor?.refresh()
            useWifiOnly.postValue(newValue)
        }
    }

    @UiThread
    fun toggleRelayShare() {
        val newValue = relayShare.value != true
        if (newValue && !RelayController.hasPermissions(coreContext.context)) {
            // the fragment asks for the "Nearby devices" permission, then calls setRelayShare
            requestRelayPermissionsEvent.value = Event(true)
            return
        }
        setRelayShare(newValue)
    }

    @UiThread
    fun setRelayShare(on: Boolean) {
        val value = on && RelayController.hasPermissions(coreContext.context)
        relayShare.value = value
        coreContext.postOnCoreThread { core ->
            core.config.setBool(RelayController.SECTION, RelayController.SHARE, value)
            core.config.sync()
            coreContext.relayController.update(core, "setting changed")
        }
    }

    @UiThread
    fun toggleIpv6() {
        val newValue = allowIpv6.value == false
        coreContext.postOnCoreThread { core ->
            core.isIpv6Enabled = newValue
            allowIpv6.postValue(newValue)
        }
    }

    @UiThread
    fun toggleUserInterfaceExpand() {
        expandUserInterface.value = expandUserInterface.value == false
    }

    @UiThread
    fun toggleAutoShowDialpad() {
        val newValue = autoShowDialpad.value == false
        coreContext.postOnCoreThread { core ->
            corePreferences.automaticallyShowDialpad = newValue
            autoShowDialpad.postValue(newValue)
        }
    }

    @UiThread
    fun setTheme(themeValue: Int) {
        coreContext.postOnCoreThread {
            corePreferences.darkMode = themeValue
            Log.i("$TAG Theme [$themeValue] saved")
        }
        theme.value = themeValue
    }

    @UiThread
    fun setColor(colorName: String) {
        coreContext.postOnCoreThread {
            corePreferences.themeMainColor = colorName
            Log.i("$TAG Color [$colorName] saved")
        }
        color.value = colorName
    }

    @UiThread
    fun toggleTunnelExpand() {
        expandTunnel.value = expandTunnel.value == false
    }

    @WorkerThread
    private fun setupTunnel() {
        // Tunnel mode values are 0, 1 and 2, we can use selected item position directly
        val tunnelConfig = coreContext.core.tunnel
        if (tunnelConfig != null) {
            val mainTunnel = tunnelConfig.servers.firstOrNull()
            if (mainTunnel != null) {
                tunnelMainHost.postValue(mainTunnel.host)
                tunnelMainPort.postValue(mainTunnel.port.toString())
                if (tunnelConfig.isDualModeEnabled) {
                    tunnelDualHost.postValue(mainTunnel.host2)
                    tunnelDualPort.postValue(mainTunnel.port2.toString())
                }
            }
            tunnelDualMode.postValue(tunnelConfig.isDualModeEnabled)
            tunnelModeStored = tunnelConfig.mode.ordinal
            tunnelModeIndex.postValue(tunnelConfig.mode.ordinal)
            // While a provisioning fetch holds [tunnel] an_multipath, the held value
            val store = TunnelModeChoiceStore(coreContext.core.config)
            val multipath = TunnelMultipathPolicy.parseMode(TunnelModeChoice.multipath(store))
            if (TunnelModeChoice.isMultipathHeld(store)) {
                Log.i(
                    "$TAG Tunnel multipath shown from the value held during the provisioning fetch [${TunnelMultipathPolicy.valueOf(multipath)}]"
                )
            }
            tunnelMultipathStored = multipath
            tunnelMultipathIndex.postValue(multipath)
        } else {
            Log.w("$TAG No tunnel config found!")
            tunnelModeIndex.postValue(0)
        }
    }

    @UiThread
    fun toggleTunnelDualMode() {
        tunnelDualMode.value = tunnelDualMode.value == false
    }

    /* The "Keep calls up with mobile data" choice is stored as soon as it is made, and handed
     * to the tunnel library: a choice that only lived in this screen until onPause was easy
     * to lose without any trace in the logs. */
    @UiThread
    fun selectTunnelMultipath(index: Int) {
        val stored = tunnelMultipathStored ?: return // not loaded yet: the spinner's first layout
        tunnelMultipathIndex.value = index
        if (index == stored) return
        tunnelMultipathStored = index
        val value = TunnelMultipathPolicy.valueOf(index)
        coreContext.postOnCoreThread { core ->
            val held = TunnelModeChoice.setMultipath(TunnelModeChoiceStore(core.config), value)
            core.config.sync()
            Log.i(
                "$TAG Tunnel multipath (keep calls up with mobile data) set to [$value]${if (held) " (held during the provisioning fetch)" else ""}"
            )
            coreContext.tunnelMultipath.onModeChanged(core)
        }
    }

    @UiThread
    fun saveTunnelConfig() {
        // null until the stored mode was shown: the spinner reports its first item before that
        val modeIndex = tunnelModeIndex.value
        coreContext.postOnCoreThread { core ->
            if (core.tunnelAvailable()) {
                val tunnel = core.tunnel
                val loadedMode = tunnelModeStored
                val mode = if (loadedMode != null && modeIndex != null) {
                    Tunnel.Mode.fromInt(modeIndex)
                } else {
                    tunnel?.mode ?: Tunnel.Mode.Disable
                }
                // Keep the Auto mode probe settings (UDP mirror port and delay) that came
                // from provisioning: the UI does not show them, and a new TunnelConfig
                // would reset the mirror port to 12345, where our server does not answer,
                // so Auto mode would always use the tunnel.
                val previous = tunnel?.servers?.firstOrNull()
                tunnel?.cleanServers()

                val config = Factory.instance().createTunnelConfig()
                config.host = tunnelMainHost.value.orEmpty().trim()
                config.port = tunnelMainPort.value?.toIntOrNull() ?: 0
                config.remoteUdpMirrorPort = previous?.remoteUdpMirrorPort ?: DEFAULT_TUNNEL_MIRROR_PORT
                config.delay = previous?.delay ?: DEFAULT_TUNNEL_MIRROR_DELAY_MS

                tunnel?.isDualModeEnabled = tunnelDualMode.value == true
                if (tunnelDualMode.value == true) {
                    config.host2 = tunnelDualHost.value.orEmpty().trim()
                    config.port2 = tunnelDualPort.value?.toIntOrNull() ?: 0
                }

                // Add the server before setting the mode: switching to Auto starts the UDP
                // mirror probe at once, and with an empty server list it gives up.
                tunnel?.addServer(config)
                tunnel?.mode = mode
                if (loadedMode != null && modeIndex != null && modeIndex != loadedMode) {
                    // Only a mode the user changed here is kept over the one provisioning sends at each start
                    val chosen = TunnelModeChoice.modeOf(modeIndex)
                    TunnelModeChoice.remember(TunnelModeChoiceStore(core.config), chosen)
                    tunnelModeStored = modeIndex
                    Log.i("$TAG Tunnel mode [$chosen] chosen in Settings, kept over provisioning from now on")
                }
                val multipath = TunnelMultipathPolicy.valueOf(
                    tunnelMultipathStored ?: tunnelMultipathIndex.value ?: 0
                )
                // During a provisioning fetch this changes the held value (the live key follows it, but is
                // never set to off), so it is neither taken for the server's rollback nor lost when the held
                // value is put back
                val held = TunnelModeChoice.setMultipath(TunnelModeChoiceStore(core.config), multipath)
                core.config.sync()
                Log.i(
                    "$TAG Tunnel configuration added into Core, an_multipath=$multipath${if (held) " (held during the provisioning fetch)" else ""}"
                )
            }
        }
    }

    @UiThread
    fun toggleSendLogsToCrashlytics() {
        val newValue = sendLogsToCrashlytics.value == false

        coreContext.postOnCoreThread {
            corePreferences.sendLogsToCrashlytics = newValue
            sendLogsToCrashlytics.postValue(newValue)
            coreContext.updateCrashlyticsEnabledSetting(newValue)
        }
    }

    @UiThread
    fun toggleStartAtBoot() {
        val newValue = startAtBoot.value == false

        coreContext.postOnCoreThread {
            corePreferences.autoStart = newValue
            startAtBoot.postValue(newValue)
        }
    }

    @UiThread
    fun toggleCallAssist() {
        val newValue = callAssist.value == false

        coreContext.postOnCoreThread {
            corePreferences.callAssist = newValue
            callAssist.postValue(newValue)
        }
    }

    @UiThread
    fun toggleShowSipDetails() {
        val newValue = showSipDetails.value == false

        coreContext.postOnCoreThread {
            corePreferences.showSipDetails = newValue
            showSipDetails.postValue(newValue)
        }
    }

    @UiThread
    fun toggleAutoLogUpload() {
        val newValue = autoLogUpload.value == false

        coreContext.postOnCoreThread { core ->
            corePreferences.autoLogUploadUserDisabled = !newValue
            autoLogUpload.postValue(newValue)
            coreContext.autoLogUploader.updateSchedule(core)
        }
    }

    @UiThread
    fun toggleKeepAliveThirdPartyAccountService() {
        val newValue = keepAliveThirdPartyAccountsService.value == false

        coreContext.postOnCoreThread {
            corePreferences.keepServiceAlive = newValue
            keepAliveThirdPartyAccountsService.postValue(newValue)
            if (newValue) {
                coreContext.startKeepAliveService()
            } else {
                coreContext.stopKeepAliveService()
            }
            keepAliveServiceSettingChangedEvent.postValue(Event(true))
        }
    }

    @WorkerThread
    private fun setupMediaEncryption() {
        val core = coreContext.core

        mediaEncryptionLabels.clear()
        mediaEncryptionValues.clear()

        var index = 0
        val defaultMediaEncryption = core.mediaEncryption
        Log.i("$TAG Current media encryption is [$defaultMediaEncryption]")
        for (encryption in MediaEncryption.entries) {
            if (core.isMediaEncryptionSupported(encryption)) {
                if (encryption == MediaEncryption.ZRTP) {
                    if (core.postQuantumAvailable) {
                        Log.i("$TAG Post Quantum ZRTP is available")
                        mediaEncryptionLabels.add(
                            AppUtils.getString(
                                R.string.call_stats_media_encryption_zrtp_post_quantum
                            )
                        )
                    } else {
                        Log.i(
                            "$TAG Post Quantum ZRTP isn't available, will use classic ZRTP instead"
                        )
                        mediaEncryptionLabels.add(encryption.toString())
                    }
                } else {
                    mediaEncryptionLabels.add(encryption.toString())
                }
                mediaEncryptionValues.add(encryption)
                if (encryption == defaultMediaEncryption) {
                    mediaEncryptionIndex.postValue(index)
                }
                index += 1
            }
        }

        mediaEncryptionMandatory.postValue(core.isMediaEncryptionMandatory)
    }

    @UiThread
    fun setMediaEncryption(index: Int) {
        coreContext.postOnCoreThread { core ->
            val mediaEncryption = mediaEncryptionValues[index]
            core.mediaEncryption = mediaEncryption

            if (mediaEncryption == MediaEncryption.None) {
                core.isMediaEncryptionMandatory = false
                mediaEncryptionMandatory.postValue(false)
            }
        }
    }

    @UiThread
    fun toggleMediaEncryptionMandatory() {
        val newValue = mediaEncryptionMandatory.value == false

        coreContext.postOnCoreThread { core ->
            core.isMediaEncryptionMandatory = newValue
            mediaEncryptionMandatory.postValue(newValue)
        }
    }

    @UiThread
    fun toggleRfc2833Dtmf() {
        val newValue = rfc2833Dtmf.value == false

        coreContext.postOnCoreThread { core ->
            core.useRfc2833ForDtmf = newValue
            rfc2833Dtmf.postValue(newValue)
        }
    }

    @UiThread
    fun toggleSipInfoDtmf() {
        val newValue = sipInfoDtmf.value == false

        coreContext.postOnCoreThread { core ->
            core.useInfoForDtmf = newValue
            sipInfoDtmf.postValue(newValue)
        }
    }

    @UiThread
    fun toggleUseProximitySensor() {
        val newValue = useProximitySensor.value == false

        coreContext.postOnCoreThread {
            corePreferences.useProximitySensor = newValue
            useProximitySensor.postValue(newValue)
        }
    }

    @UiThread
    fun toggleEarlyMediaExpand() {
        expandEarlyMedia.value = expandEarlyMedia.value == false
    }

    @UiThread
    fun toggleAcceptEarlyMedia() {
        val newValue = acceptEarlyMedia.value == false

        coreContext.postOnCoreThread { core ->
            corePreferences.acceptEarlyMedia = newValue
            acceptEarlyMedia.postValue(newValue)
        }
    }

    @UiThread
    fun toggleRingDuringEarlyMedia() {
        val newValue = ringDuringEarlyMedia.value == false

        coreContext.postOnCoreThread { core ->
            core.ringDuringIncomingEarlyMedia = newValue
            ringDuringEarlyMedia.postValue(newValue)
        }
    }

    @UiThread
    fun toggleAllowOutgoingEarlyMedia() {
        val newValue = allowOutgoingEarlyMedia.value == false

        coreContext.postOnCoreThread { core ->
            corePreferences.allowOutgoingEarlyMedia = newValue
            allowOutgoingEarlyMedia.postValue(newValue)
        }
    }

    @UiThread
    fun toggleAutoAnswerExpand() {
        expandAutoAnswer.value = expandAutoAnswer.value == false
    }

    @UiThread
    fun toggleEnableAutoAnswerIncomingCalls() {
        val newValue = autoAnswerIncomingCalls.value == false

        coreContext.postOnCoreThread { core ->
            corePreferences.autoAnswerEnabled = newValue
            autoAnswerIncomingCalls.postValue(newValue)
        }
    }

    @UiThread
    fun updateAutoAnswerIncomingCallsDelay(newValue: String) {
        if (newValue.isNotEmpty()) {
            try {
                val delay = newValue.toInt()
                coreContext.postOnCoreThread {
                    corePreferences.autoAnswerDelay = delay
                }
            } catch (nfe: NumberFormatException) {
                Log.e("$TAG Ignoring new auto answer incoming calls delay as it can't be converted to int: $nfe")
            }
        }
    }

    @UiThread
    fun toggleEnableAutoAnswerIncomingCallsWithVideoDirectionSendReceive() {
        val newValue = autoAnswerIncomingCallsWithVideoDirectionSendReceive.value == false

        coreContext.postOnCoreThread { core ->
            corePreferences.autoAnswerVideoCallsWithVideoDirectionSendReceive = newValue
            autoAnswerIncomingCallsWithVideoDirectionSendReceive.postValue(newValue)
        }
    }

    @UiThread
    fun updateDeviceName() {
        coreContext.postOnCoreThread {
            val newDeviceName = deviceName.value.orEmpty().trim()
            if (newDeviceName != corePreferences.deviceName) {
                corePreferences.deviceName = newDeviceName
                Log.i(
                    "$TAG Updated device name to [${corePreferences.deviceName}], re-compute user-agent"
                )
                coreContext.computeUserAgent()
            }
        }
    }

    @UiThread
    fun updateSharingServersUrl() {
        val newFileSharingServerUrl = fileSharingServerUrl.value.orEmpty().trim()
        val newLogsSharingServerUrl = logsSharingServerUrl.value.orEmpty().trim()
        coreContext.postOnCoreThread { core ->
            // Only an edited field is saved: the fields show the URLs without their query
            val shownFileSharing = shownFileSharingServerUrl
            if (shownFileSharing != null && newFileSharingServerUrl.isNotEmpty() &&
                newFileSharingServerUrl != shownFileSharing.trim()
            ) {
                Log.i("$TAG Updated file sharing server URL to [${LogUploadReference.redact(newFileSharingServerUrl)}]")
                core.fileTransferServer = newFileSharingServerUrl
                shownFileSharingServerUrl = newFileSharingServerUrl
            }

            val shownLogsSharing = shownLogsSharingServerUrl
            if (shownLogsSharing != null && newLogsSharingServerUrl.isNotEmpty() &&
                newLogsSharingServerUrl != shownLogsSharing.trim()
            ) {
                Log.i("$TAG Updated logs upload server URL to [${LogUploadReference.redact(newLogsSharingServerUrl)}]")
                core.logCollectionUploadServerUrl = newLogsSharingServerUrl
                shownLogsSharingServerUrl = newLogsSharingServerUrl
            }
        }
    }

    // Last input sent through Download & apply; it has already been fetched (and rolled back if it failed),
    // so it mustn't be saved again when leaving the screen
    private var downloadedRemoteProvisioningInput: String? = null

    /**
     * [leaving]: the user is done with the screen (not rotating it, or pausing it for another app or a call):
     * only then is a changed link applied, so a half-typed one is never fetched.
     */
    @UiThread
    fun updateRemoteProvisioningUrl(leaving: Boolean) {
        if (!leaving) return
        coreContext.postOnCoreThread { core ->
            val input = remoteProvisioningUrl.value.orEmpty()
            if (input == downloadedRemoteProvisioningInput) {
                return@postOnCoreThread
            }
            // The field moved on from the downloaded input, which no longer reflects what's configured
            downloadedRemoteProvisioningInput = null

            if (input.isBlank()) {
                if (!core.provisioningUri.isNullOrEmpty()) {
                    coreContext.disableRemoteProvisioning()
                }
                return@postOnCoreThread
            }

            val url = ProvisioningUrl.parse(input)
            if (url == null) {
                Log.e("$TAG [$input] isn't a valid remote provisioning URL, not saving it")
                coreContext.showInvalidProvisioningUrlToast()
                return@postOnCoreThread
            }

            if (url != core.provisioningUri) {
                downloadedRemoteProvisioningInput = input
                if (core.callsNb > 0) {
                    // Applying restarts the Core, which would end the call: applied once the last call is over
                    Log.i("$TAG Remote provisioning URI changed to [$url] during a call, applied when the call ends")
                    coreContext.applyRemoteProvisioningAfterCalls(url)
                    return@postOnCoreThread
                }
                // Applied now like Download & apply, a link or a QR code: saved for the next Core start only, the
                // accounts it replaces were never unregistered (their contact is gone before app code runs again)
                Log.i("$TAG Remote provisioning URI changed to [$url], applying it now")
                coreContext.applyRemoteProvisioning(url)
            }
        }
    }

    @UiThread
    fun downloadAndApplyRemoteProvisioning() {
        coreContext.postOnCoreThread {
            val input = remoteProvisioningUrl.value.orEmpty()
            val url = ProvisioningUrl.parse(input)
            if (url == null) {
                Log.e("$TAG [$input] isn't a valid remote provisioning URL, not downloading it")
                coreContext.showInvalidProvisioningUrlToast()
                return@postOnCoreThread
            }

            Log.i("$TAG Downloading and applying remote provisioning from [$url]")
            downloadedRemoteProvisioningInput = input
            coreContext.applyRemoteProvisioning(url)
        }
    }

    @UiThread
    fun toggleAudioDevicesExpand() {
        expandAudioDevices.value = expandAudioDevices.value == false
    }

    @UiThread
    fun setInputAudioDevice(index: Int) {
        coreContext.postOnCoreThread { core ->
            val audioDevice = inputAudioDeviceValues[index]
            core.defaultInputAudioDevice = audioDevice
        }
    }

    @UiThread
    fun setOutputAudioDevice(index: Int) {
        coreContext.postOnCoreThread { core ->
            val audioDevice = outputAudioDeviceValues[index]
            core.defaultOutputAudioDevice = audioDevice
        }
    }

    @WorkerThread
    private fun setupAudioDevices() {
        val core = coreContext.core

        inputAudioDeviceLabels.clear()
        inputAudioDeviceValues.clear()
        outputAudioDeviceLabels.clear()
        outputAudioDeviceValues.clear()

        var inputIndex = 0
        val defaultInputAudioDevice = core.defaultInputAudioDevice
        Log.i("$TAG Current default input audio device ID is [${defaultInputAudioDevice?.id}]")
        for (audioDevice in core.extendedAudioDevices) {
            if (audioDevice.hasCapability(AudioDevice.Capabilities.CapabilityRecord)) {
                Log.i("$TAG Found record device [${audioDevice.deviceName}] with audio driver [${audioDevice.driverName}] and type [${audioDevice.type}]")
                inputAudioDeviceLabels.add(LinphoneUtils.getAudioDeviceName(audioDevice))
                inputAudioDeviceValues.add(audioDevice)
                if (audioDevice.id == defaultInputAudioDevice?.id) {
                    inputAudioDeviceIndex.postValue(inputIndex)
                }
                inputIndex += 1
            }
        }

        var outputIndex = 0
        val defaultOutputAudioDevice = core.defaultOutputAudioDevice
        Log.i("$TAG Current default output audio device is [${defaultOutputAudioDevice?.id}]")
        for (audioDevice in core.extendedAudioDevices) {
            if (audioDevice.hasCapability(AudioDevice.Capabilities.CapabilityPlay)) {
                Log.i("$TAG Found playback device [${audioDevice.deviceName}] with audio driver [${audioDevice.driverName}] and type [${audioDevice.type}]")
                outputAudioDeviceLabels.add(LinphoneUtils.getAudioDeviceName(audioDevice))
                outputAudioDeviceValues.add(audioDevice)
                if (audioDevice.id == defaultOutputAudioDevice?.id) {
                    outputAudioDeviceIndex.postValue(outputIndex)
                }
                outputIndex += 1
            }
        }
    }

    @UiThread
    fun toggleAudioCodecsExpand() {
        expandAudioCodecs.value = expandAudioCodecs.value == false
    }

    @UiThread
    fun toggleVideoCodecsExpand() {
        expandVideoCodecs.value = expandVideoCodecs.value == false
    }

    @WorkerThread
    private fun setupCodecs() {
        val core = coreContext.core

        val audioCodecsList = arrayListOf<CodecModel>()
        for (payload in core.audioPayloadTypes) {
            val model = CodecModel(
                payload.mimeType,
                payload.clockRate,
                payload.channels,
                null,
                true,
                payload.enabled()
            ) { enabled ->
                payload.enable(enabled)
            }
            audioCodecsList.add(model)
        }
        audioCodecs.postValue(audioCodecsList)

        val videoCodecsList = arrayListOf<CodecModel>()
        for (payload in core.videoPayloadTypes) {
            val model = CodecModel(payload.mimeType, -1, 0, payload.recvFmtp, false, payload.enabled()) { enabled ->
                payload.enable(enabled)
            }
            videoCodecsList.add(model)
        }
        videoCodecs.postValue(videoCodecsList)
    }

    @WorkerThread
    private fun echoCancellerCalibrationFinished(status: EcCalibratorStatus, delay: Int) {
        val value = when (status) {
            EcCalibratorStatus.DoneNoEcho -> {
                echoCancellerEnabled.postValue(false)
                AppUtils.getString(R.string.settings_calls_calibrate_echo_canceller_done_no_echo)
            }
            EcCalibratorStatus.Done -> {
                echoCancellerEnabled.postValue(true)
                AppUtils.getString(R.string.settings_calls_calibrate_echo_canceller_done).format(
                    delay
                )
            }
            EcCalibratorStatus.Failed -> {
                AppUtils.getString(R.string.settings_calls_calibrate_echo_canceller_failed)
            }
            else -> ""
        }
        calibratedEchoCancellerValue.postValue(value)
    }

    @UiThread
    fun toggleDeveloperSettings() {
        val newValue = showDeveloperSettings.value == false

        coreContext.postOnCoreThread {
            corePreferences.showDeveloperSettings = newValue
            showDeveloperSettings.postValue(newValue)
        }
    }

    @UiThread
    fun reloadShowDeveloperSettings() {
        coreContext.postOnCoreThread {
            showDeveloperSettings.postValue(corePreferences.showDeveloperSettings)
        }
    }

    @UiThread
    fun toggleLogcat() {
        val newValue = logcat.value == false
        coreContext.postOnCoreThread {
            corePreferences.printLogsInLogcat = newValue
            coreContext.updateLogcatEnabledSetting(newValue)
            Factory.instance().enableLogcatLogs(newValue)
            logcat.postValue(newValue)
        }
    }

    @UiThread
    fun toggleConferencesEndToEndEncryption() {
        val newValue = createEndToEndEncryptedConferences.value == false

        coreContext.postOnCoreThread {
            corePreferences.createEndToEndEncryptedMeetingsAndGroupCalls = newValue
            createEndToEndEncryptedConferences.postValue(newValue)
        }
    }

    @UiThread
    fun toggleEnableVuMeters() {
        val newValue = enableVuMeters.value == false

        coreContext.postOnCoreThread {
            corePreferences.showMicrophoneAndSpeakerVuMeters = newValue
            enableVuMeters.postValue(newValue)
        }
    }

    @UiThread
    fun toggleEnableAdvancedCallStats() {
        val newValue = advancedCallStatsEnabled.value == false

        coreContext.postOnCoreThread {
            corePreferences.showAdvancedCallStats = newValue
            advancedCallStatsEnabled.postValue(newValue)
        }
    }

    @UiThread
    fun toggleDisableTelecomManager() {
        val newValue = telecomManagerDisabled.value == false

        coreContext.postOnCoreThread {
            if (newValue) {
                corePreferences.useTelecomManager = false
                coreContext.telecomManager.disable()
                telecomManagerDisabled.postValue(true)
            } else {
                // The switch and the setting show what is in use: no Telecom feature or a failed registration
                // leaves it off
                val enabled = coreContext.telecomManager.enable()
                corePreferences.useTelecomManager = enabled
                telecomManagerDisabled.postValue(!enabled)
            }
        }
    }

    @UiThread
    fun updatePushCompatibleDomainsList() {
        coreContext.postOnCoreThread {
            val flatValue = pushCompatibleDomainsList.value.orEmpty().trim()
            Log.d("$TAG Updating push compatible domains list using user input [$flatValue]")
            val newList = flatValue.split(",").toTypedArray()
            corePreferences.pushNotificationCompatibleDomains = newList
        }
    }

    @UiThread
    fun clearNativeFriendsDatabase() {
        coreContext.postOnCoreThread { core ->
            val list = core.getFriendListByName(NATIVE_ADDRESS_BOOK_FRIEND_LIST)
            if (list != null) {
                val friends = list.friends
                Log.i("$TAG Friend list to remove found with [${friends.size}] friends")
                for (friend in friends) {
                    list.removeFriend(friend)
                }
                core.removeFriendList(list)
                Log.i("$TAG Friend list [$NATIVE_ADDRESS_BOOK_FRIEND_LIST] removed")
            }
            showGreenToast(R.string.settings_developer_cleared_native_friends_in_database_toast, R.drawable.trash_simple)
        }
    }

    @UiThread
    fun clearOrphanAuthInfo() {
        coreContext.postOnCoreThread { core ->
            var count = 0
            for (authInfo in core.authInfoList) {
                val username = authInfo.username
                if (username == null) {
                    Log.i("$TAG Removing auth info [$authInfo] without username")
                    core.removeAuthInfo(authInfo)
                    count += 1
                } else {
                    val account = core.accountList.find {
                        it.params.identityAddress?.username == username
                    }
                    if (account == null) {
                        Log.i("$TAG Removing auth info [$authInfo] with username [$username] for which no account was found")
                        core.removeAuthInfo(authInfo)
                        count += 1
                    }
                }
            }
            if (count == 0) {
                showGreenToast(R.string.settings_developer_no_auth_info_removed_toast, R.drawable.trash_simple)
            } else {
                val message = AppUtils.getStringWithPlural(R.plurals.settings_developer_cleared_auth_info_toast, count, "$count")
                showFormattedGreenToast(message, R.drawable.warning_circle)
            }
        }
    }
}
