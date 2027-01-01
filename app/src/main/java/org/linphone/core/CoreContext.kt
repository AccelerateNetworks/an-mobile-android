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
package org.linphone.core

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Context.POWER_SERVICE
import android.content.Context.SENSOR_SERVICE
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.AnyThread
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.core.text.isDigitsOnly
import androidx.lifecycle.MutableLiveData
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlin.system.exitProcess
import org.linphone.BuildConfig
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.compatibility.Compatibility
import org.linphone.contacts.ContactsManager
import org.linphone.contacts.PresencePausePolicy
import org.linphone.core.callassist.CallAssistManager
import org.linphone.core.history.HistorySync
import org.linphone.core.relay.RelayController
import org.linphone.core.tools.Log
import org.linphone.notifications.NotificationsManager
import org.linphone.telecom.TelecomManager
import org.linphone.ui.main.settings.ringpriority.RingPriority
import org.linphone.ui.main.settings.ringpriority.RingPriorityDevice
import org.linphone.utils.AbandonedChatRooms
import org.linphone.utils.ActivityMonitor
import org.linphone.utils.AppUtils
import org.linphone.utils.AudioUtils
import org.linphone.utils.ConfigChanges
import org.linphone.utils.Event
import org.linphone.utils.FileUtils
import org.linphone.utils.LinphoneUtils
import org.linphone.utils.OutgoingAudioRoutePolicy
import org.linphone.utils.ProvisioningUrl
import org.linphone.utils.PushTokenRedactor

class CoreContext
    @UiThread
    constructor(val context: Context) : HandlerThread("Core Thread") {
    companion object {
        private const val TAG = "[Core Context]"

        private const val PROVISIONING_UNREGISTER_WAIT_MS = 5000L

        // Leaves of an abandoned conversation tried per run of the app, each time its account registers (a server
        // that refuses the leave doesn't get one at every reconnection)
        private const val MAX_LEAVE_ATTEMPTS = 3

        // One leave every 550 ms per account at most (2 a second with room for the send jitter), not a burst
        private const val LEAVE_INTERVAL_MS = 550L

        // Written by the SDK itself while it starts, whatever the provisioning fetch brought
        private val CONFIG_KEYS_WRITTEN_AT_START = setOf("sip/linphone_specs")
    }

    lateinit var core: Core

    fun isCoreAvailable(): Boolean {
        return ::core.isInitialized
    }

    val contactsManager = ContactsManager()

    val voicemailCountWatcher = VoicemailCountWatcher()

    val notificationsManager = NotificationsManager(context)

    // an-tunnel: second (cellular) path for calls while on Wi-Fi
    val tunnelMultipath = TunnelMultipath(context)

    // In-call captions, menu buttons and Hold For Me; lives here so its alerts outlive the call screen
    val callAssist: CallAssistManager by lazy { CallAssistManager(context) }

    val telecomManager = TelecomManager(context)

    @get:AnyThread
    val sdkVersion: String by lazy {
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        val sdkBuildType = org.linphone.core.BuildConfig.BUILD_TYPE
        "$sdkVersion ($sdkBranch, $sdkBuildType)"
    }

    private val activityMonitor = ActivityMonitor()

    private val mainThread = Handler(Looper.getMainLooper())

    var defaultAccountHasVideoConferenceFactoryUri: Boolean = false

    var bearerAuthInfoPendingPasswordUpdate: AuthInfo? = null
    var digestAuthInfoPendingPasswordUpdate: AuthInfo? = null

    var isConnectedToAndroidAuto: Boolean = false

    val bearerAuthenticationRequestedEvent: MutableLiveData<Event<Pair<String, String?>>> by lazy {
        MutableLiveData()
    }

    val digestAuthenticationRequestedEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    val clearAuthenticationRequestDialogEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val refreshMicrophoneMuteStateEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val showGreenToastEvent: MutableLiveData<Event<Pair<Int, Int>>> by lazy {
        MutableLiveData()
    }

    val showRedToastEvent: MutableLiveData<Event<Pair<Int, Int>>> by lazy {
        MutableLiveData()
    }

    val showFormattedRedToastEvent: MutableLiveData<Event<Pair<String, Int>>> by lazy {
        MutableLiveData()
    }

    val provisioningAppliedEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    private var filesToExportToNativeMediaGallery = arrayListOf<String>()
    val filesToExportToNativeMediaGalleryEvent: MutableLiveData<Event<List<String>>> by lazy {
        MutableLiveData()
    }

    private var keepAliveServiceStarted = false

    private lateinit var proximityWakeLock: PowerManager.WakeLock

    @SuppressLint("HandlerLeak")
    private lateinit var coreThread: Handler

    // Replaces the SDK's network monitor, see NetworkReachabilityMonitor; [app] own_network_monitor=0 turns it off
    var networkMonitor: NetworkReachabilityMonitor? = null

    // "Share my connection with my computer" (Bluetooth LE relay over cellular data)
    val relayController: RelayController by lazy { RelayController(context) }

    lateinit var autoLogUploader: AutoLogUploader
        private set

    lateinit var historySync: HistorySync
        private set

    // drops the second copy of a text the PBX sent twice (same X-Message-ID)
    lateinit var inboundDedupe: InboundMessageDedupe
        private set

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        @WorkerThread
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!addedDevices.isNullOrEmpty()) {
                Log.i("$TAG [${addedDevices.size}] new device(s) have been added:")
                var atLeastOneNewDeviceIsBluetooth = false
                var atLeastOneNewDeviceIsHeadset = false
                for (device in addedDevices) {
                    Log.i(
                        "$TAG Added device [${device.productName}] with ID [${device.id}] and type [${device.type}]"
                    )

                    when (device.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEARING_AID -> {
                            atLeastOneNewDeviceIsBluetooth = true
                        }

                        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> {
                            atLeastOneNewDeviceIsHeadset = true
                        }
                        else -> {}
                    }
                }

                Log.i("$TAG Reloading sound devices in 500ms")
                postOnCoreThreadDelayed({
                    Log.i("$TAG Reloading sound devices")
                    core.reloadSoundDevices()

                    if (atLeastOneNewDeviceIsBluetooth && core.callsNb > 0 && corePreferences.routeAudioToBluetoothWhenPossible) {
                        Log.i("$TAG It seems a bluetooth device is now available, trying to route audio to it")
                        AudioUtils.routeAudioBluetoothOrHearingAid()
                    } else if (atLeastOneNewDeviceIsHeadset && core.callsNb > 0) {
                        Log.i("$TAG It seems a headset or headphones device is now available, trying to route audio to it")
                        AudioUtils.routeAudioToHeadset()
                    }
                }, 500)
            }
        }

        @WorkerThread
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!removedDevices.isNullOrEmpty()) {
                Log.i("$TAG [${removedDevices.size}] existing device(s) have been removed")
                for (device in removedDevices) {
                    Log.i(
                        "$TAG Removed device [${device.id}][${device.productName}][${device.type}]"
                    )
                }

                Log.i("$TAG Reloading sound devices in 500ms")
                postOnCoreThreadDelayed({
                    Log.i("$TAG Reloading sound devices")
                    core.reloadSoundDevices()
                }, 500)
            }
        }
    }

    private var previousCallState = Call.State.Idle

    // registration bookkeeping for the presence refresh after a lost connection (core thread only)
    private val lastRegistrationStates = HashMap<String, RegistrationState?>()
    private val hadRegistration = HashSet<String>()
    private val leaveAttempts = HashMap<String, Int>()
    private val nextLeaveAt = HashMap<String, Long>()
    private val lastLeaveAt = HashMap<String, Long>()
    private var configBeforeProvisioning: String? = null

    // No delivered notice to a phone number: the SDK checks the Core-wide switch right after these callbacks
    private val phoneNoticesListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            PhoneReadNotices.beforeDeliveredNotice(core, chatRoom, arrayOf(message))
            PhoneReadNotices.watchDownloads(chatRoom, arrayOf(message))
            coreThread.post { PhoneReadNotices.afterDeliveredNotices(core) }
        }

        @WorkerThread
        override fun onMessagesReceived(core: Core, chatRoom: ChatRoom, messages: Array<out ChatMessage?>) {
            PhoneReadNotices.beforeDeliveredNotice(core, chatRoom, messages)
            PhoneReadNotices.watchDownloads(chatRoom, messages)
            coreThread.post { PhoneReadNotices.afterDeliveredNotices(core) }
        }
    }

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onPushNotificationReceived(core: Core, payload: String?) {
            // Runs before the Core heals its connections for the push; with auto_net_state_mon=0 its own
            // "assume reachable" does nothing, so the monitor has to say it
            networkMonitor?.onPushReceived()
        }

        @WorkerThread
        override fun onDefaultAccountChanged(core: Core, account: Account?) {
            defaultAccountHasVideoConferenceFactoryUri = account?.params?.audioVideoConferenceFactoryAddress != null

            val defaultDomain = corePreferences.defaultDomain
            val isAccountOnDefaultDomain = account?.params?.domain == defaultDomain
            val domainFilter = corePreferences.contactsFilter
            Log.i("$TAG Currently selected filter is [$domainFilter]")

            if (!isAccountOnDefaultDomain && domainFilter == defaultDomain) {
                corePreferences.contactsFilter = "*"
                Log.i(
                    "$TAG New default account isn't on default domain, changing filter to any SIP contacts instead"
                )
            } else if (isAccountOnDefaultDomain && domainFilter != "") {
                corePreferences.contactsFilter = defaultDomain
                Log.i("$TAG New default account is on default domain, using that domain as filter instead of wildcard")
            }
        }

        @WorkerThread
        override fun onMessagesReceived(
            core: Core,
            chatRoom: ChatRoom,
            messages: Array<out ChatMessage?>
        ) {
            if (corePreferences.makePublicMediaFilesDownloaded && core.maxSizeForAutoDownloadIncomingFiles >= 0) {
                for (message in messages) {
                    // Never do auto media export for ephemeral messages!
                    if (message?.isEphemeral == true) continue
                    if (inboundDedupe.wasDropped(message)) continue

                    for (content in message?.contents.orEmpty()) {
                        if (content.isFile) {
                            val path = content.filePath
                            if (path.isNullOrEmpty()) continue

                            val mime = "${content.type}/${content.subtype}"
                            val mimeType = FileUtils.getMimeType(mime)
                            when (mimeType) {
                                FileUtils.MimeType.Image, FileUtils.MimeType.Video, FileUtils.MimeType.Audio -> {
                                    Log.i("$TAG Added file path [$path] to the list of media to export to native media gallery")
                                    filesToExportToNativeMediaGallery.add(path)
                                }
                                else -> {}
                            }
                        }
                    }
                }
            }

            if (filesToExportToNativeMediaGallery.isNotEmpty()) {
                Log.i("$TAG Creating event with [${filesToExportToNativeMediaGallery.size}] files to export to native media gallery")
                filesToExportToNativeMediaGalleryEvent.postValue(Event(filesToExportToNativeMediaGallery))
            }
        }

        @WorkerThread
        override fun onGlobalStateChanged(core: Core, state: GlobalState, message: String) {
            Log.i("$TAG Global state changed [$state]")

            if (state == GlobalState.Startup) {
                forgetRestoredInstanceId(core)
                forgetSharedInstanceId(core)
                announceInstanceToProvisioning(core)
            }
            if (state == GlobalState.Startup || state == GlobalState.Configuring) {
                // Before the remote provisioning fetch: a Core restarted for it has no DNS servers yet
                networkMonitor?.onCoreStarting()
            }

            if (state == GlobalState.On) {
                registerAgainAfterProvisioning(core)
                // provisioning may have turned the SDK's presence switch on again
                contactsManager.takeOverPresenceSwitch(core)
                // Wait for GlobalState.ON as some settings modification won't be saved
                // in RC file if Core isn't ON
                onCoreStarted()
                // Remote provisioning restarts the Core, which forgets what it was told
                networkMonitor?.onCoreOn()
                // Accounts a provisioning added since start-up
                RingPriorityDevice.applyDeviceClass(core, context)
                // Sharing follows the setting, the relay key and the tunnel servers a provisioning may have changed
                relayController.update(core, "core on")
            } else if (state == GlobalState.Shutdown) {
                onCoreStopped()
            }
        }

        @WorkerThread
        override fun onConfiguringStatus(
            core: Core,
            status: ConfiguringState?,
            message: String?
        ) {
            Log.i("$TAG Configuring state changed [$status], message is [$message]")
            // Before the SDK configures the tunnel from the fetched config (right after this callback)
            keepTunnelModeAfterProvisioning(core, status == ConfiguringState.Successful)
            if (status == ConfiguringState.Successful) {
                // The SDK only reads [misc] uuid at start (right after GlobalState.Startup), so this run keeps
                // its own id anyway; this keeps a provisioned shared one from being saved
                forgetSharedInstanceId(core)
            }
            // Read before a rollback replaces it, the failure toast depends on it
            val provisioningUri = core.provisioningUri
            // Armed only when a link, QR code or typed URL was applied (setRemoteProvisioningUri)
            val userApplied = corePreferences.provisioningRollbackPending
            if (corePreferences.provisioningRollbackPending) {
                when (status) {
                    ConfiguringState.Failed -> {
                        // Passing null disables remote provisioning, an empty string would throw
                        val previous = corePreferences.provisioningRollbackUri.takeIf { it.isNotEmpty() }
                        Log.w("$TAG Remote provisioning from [$provisioningUri] failed, restoring [$previous]")
                        core.provisioningUri = previous
                        // liblinphone may store a URI in its own spelling, so only a core still holding
                        // the failed URI counts as a refused restore (a plain string compare would wipe
                        // every account over a trailing slash or letter case)
                        val kept = core.provisioningUri
                        val restored = sameProvisioningUri(kept, previous)
                        if (!restored) {
                            Log.w("$TAG Core holds [$kept] after restoring [$previous]")
                        }
                        if (!restored && sameProvisioningUri(kept, provisioningUri) &&
                            !sameProvisioningUri(provisioningUri, previous)
                        ) {
                            // liblinphone refuses a URI it can't parse (set_provisioning_uri returns -1)
                            // and leaves the failed one in misc/config-uri, which would be retried on
                            // every launch with no rollback left to recover it (#45). Disable remote
                            // provisioning instead and remove every account, keeping its history.
                            Log.e(
                                "$TAG Failed to restore previous provisioning URI [$previous], core kept [${core.provisioningUri}]; disabling remote provisioning"
                            )
                            core.provisioningUri = null
                            if (!core.provisioningUri.isNullOrEmpty()) {
                                core.config.cleanEntry("misc", "config-uri")
                                core.config.sync()
                            }
                            removeAccountsKeepingHistory(core)
                        }
                        clearProvisioningRollback()
                    }
                    ConfiguringState.Successful -> {
                        // The served payload sets misc/config-uri itself, nothing to restore
                        clearProvisioningRollback()
                    }
                    else -> {
                        // Skipped is also what liblinphone reports when the Core stops with a fetch in flight
                        // (app killed, Core restarted), so the URI is still unconfirmed: keep the rollback
                        // and let the outcome of its next fetch decide, unless there's nothing left to fetch
                        if (core.provisioningUri.isNullOrEmpty()) {
                            Log.i("$TAG Remote provisioning is disabled, dropping pending rollback")
                            clearProvisioningRollback()
                        }
                    }
                }
            }

            if (status == ConfiguringState.Successful) {
                // No default account check here: the SDK reports Successful before it reads the served config,
                // which clears and re-creates every account and sets the default from [sip] default_proxy.
                // onCoreStarted() picks one once the Core is On.
                provisioningAppliedEvent.postValue(Event(true))
                corePreferences.firstLaunch = false
                // The provisioning URI is fetched again at every start, and a served config can change on every
                // fetch (tokens in URLs): only a link, QR code or typed URL the user applied gets the toast. The
                // changed key names (never the values) are logged either way.
                val before = configBeforeProvisioning
                configBeforeProvisioning = null
                val changed = before?.let {
                    ConfigChanges.changedKeys(it, core.config.dump()).filter { key -> key !in CONFIG_KEYS_WRITTEN_AT_START }
                }
                val changes = changed?.let { "[${it.size}] key(s) changed: ${it.take(20)}" } ?: "changes unknown"
                if (userApplied) {
                    Log.i("$TAG Remote provisioning applied as asked by the user, $changes, telling the user")
                    showGreenToastEvent.postValue(
                        Event(
                            Pair(
                                org.linphone.R.string.remote_provisioning_config_applied_toast,
                                org.linphone.R.drawable.smiley
                            )
                        )
                    )
                } else {
                    Log.i("$TAG Remote provisioning applied at start, $changes, no toast")
                }
            } else if (status == ConfiguringState.Failed) {
                showRedToastEvent.postValue(
                    Event(
                        Pair(
                            ProvisioningUrl.getProvisioningFailureMessage(message, provisioningUri),
                            org.linphone.R.drawable.warning_circle
                        )
                    )
                )
            }
        }

        @WorkerThread
        override fun onInfoReceived(core: Core, call: Call, message: InfoMessage) {
            callAssist.onInfoReceived(call, message)
        }

        @WorkerThread
        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State?,
            message: String
        ) {
            val currentState = call.state
            Log.i(
                "$TAG Call [${call.remoteAddress.asStringUriOnly()}] state changed [$currentState]"
            )
            tunnelMultipath.onCallStateChanged(core)
            updateBackgroundIterateSchedule(core)
            callAssist.onCallStateChanged(call, currentState)
            if (currentState == Call.State.End || currentState == Call.State.Error) {
                networkMonitor?.onCallEnding(call.callLog.callId.orEmpty())
            }
            if (currentState == Call.State.Released) {
                OutgoingAudioRoutePolicy.forget(call.callLog.callId)
                autoLogUploader.onCallReleased(core)
                networkMonitor?.onCallReleased(call.callLog.callId.orEmpty())
                if (core.callsNb == 0) networkMonitor?.onLastCallEnded()
                updateBackgroundIterateSchedule(core)
            }
            when (currentState) {
                Call.State.IncomingReceived -> {
                    if (corePreferences.doNotDisturb) {
                        // Do not disturb wins over auto answer; the call still lands in history
                        Log.w(
                            "$TAG Do not disturb is enabled, declining incoming call [${call.remoteAddress.asStringUriOnly()}] with Busy"
                        )
                        call.decline(Reason.Busy)
                    } else if (corePreferences.autoAnswerEnabled) {
                        val autoAnswerDelay = corePreferences.autoAnswerDelay
                        if (autoAnswerDelay == 0) {
                            Log.w("$TAG Auto answering call immediately")
                            answerCall(call, true)
                        } else {
                            Log.i("$TAG Scheduling auto answering in $autoAnswerDelay milliseconds")
                            postOnCoreThreadDelayed({
                                Log.w("$TAG Auto answering call")
                                answerCall(call, true)
                            }, autoAnswerDelay.toLong())
                        }
                    }
                }
                Call.State.IncomingEarlyMedia -> {
                    if (core.ringDuringIncomingEarlyMedia) {
                        val speaker = core.audioDevices.find {
                            it.type == AudioDevice.Type.Speaker
                        }
                        if (speaker != null) {
                            Log.i("$TAG Ringing during incoming early media enabled, make sure speaker audio device [${speaker.id}] is used")
                            call.outputAudioDevice = speaker
                        } else {
                            Log.w("$TAG No speaker device found, incoming call early media ringing will be played on default device")
                        }
                    }
                }
                Call.State.OutgoingInit -> {
                    val conferenceInfo = core.findConferenceInformationFromUri(call.remoteAddress)
                    // Do not show outgoing call view for conference calls, wait for connected state
                    if (conferenceInfo == null) {
                        postOnMainThread {
                            showCallActivity()
                        }
                    } else {
                        Log.i(
                            "$TAG Call peer address matches known conference, delaying in-call UI until Connected state"
                        )
                    }
                }
                Call.State.OutgoingRinging, Call.State.OutgoingEarlyMedia -> {
                    val userChoice = OutgoingAudioRoutePolicy.choice(call.callLog.callId)
                    if (userChoice != null && OutgoingAudioRoutePolicy.shouldReapplyChoice(currentState, userChoice)) {
                        // The local ringback (180 without SDP) only follows a device set while
                        // ringing; early media already uses the device kept by the call
                        Log.i("$TAG User picked [$userChoice] audio before the answer, keeping it in [$currentState]")
                        AudioUtils.routeAudioToType(call, userChoice)
                    } else if (corePreferences.routeAudioToBluetoothWhenPossible) {
                        Log.i("$TAG Trying to route audio to either bluetooth, hearing aid, headphones or headset if available")
                        AudioUtils.routeAudioToAnyConnectedAudioDeviceOtherThanEarpieceAndSpeaker(call)
                    }
                }
                Call.State.Connected -> {
                    postOnMainThread {
                        showCallActivity()
                    }

                    if (previousCallState == Call.State.IncomingEarlyMedia && core.ringDuringIncomingEarlyMedia && !LinphoneUtils.isVideoEnabled(call)) {
                        Log.i("$TAG Audio call is in Connected state and was in IncomingEarlyMedia before with ring during early media enabled")
                        val earpiece = core.audioDevices.find {
                            it.type == AudioDevice.Type.Earpiece
                        }
                        if (earpiece != null) {
                            Log.i("$TAG Switching audio back to earpiece ([${earpiece.id}])")
                            call.outputAudioDevice = earpiece
                        } else {
                            Log.w("$TAG No earpiece device found")
                        }
                    }

                    val userChoice = OutgoingAudioRoutePolicy.choice(call.callLog.callId)
                    if (OutgoingAudioRoutePolicy.shouldAutoRoute(corePreferences.routeAudioToBluetoothWhenPossible, userChoice)) {
                        Log.i("$TAG Call is connected, trying to route audio to either bluetooth, hearing aid, headphones or headset if available")
                        AudioUtils.routeAudioToAnyConnectedAudioDeviceOtherThanEarpieceAndSpeaker(call)
                    } else if (userChoice != null) {
                        Log.i("$TAG Call is connected, keeping the [$userChoice] audio the user picked before the answer")
                    }
                }
                Call.State.StreamsRunning -> {
                    if (previousCallState == Call.State.Connected) {
                        if (corePreferences.automaticallyStartCallRecording && !call.params.isRecording) {
                            if (call.conference == null) { // TODO: FIXME: Conference recordings are currently disabled
                                Log.i("$TAG Auto record calls is enabled, starting it now")
                                call.startRecording()
                            }
                        }

                        if (core.isInBackground) {
                            // App is in background which means user likely answered the call from the notification
                            // In this case start proximity sensor, otherwise CallActivity will handle it
                            postOnMainThread {
                                Log.i("$TAG App is in background, start proximity sensor")
                                enableProximitySensor(true)
                            }
                        }
                    }
                }
                Call.State.Error -> {
                    val errorInfo = call.errorInfo
                    Log.w(
                        "$TAG Call error reason is [${errorInfo.reason}](${errorInfo.protocolCode}): ${errorInfo.phrase}"
                    )
                    val text = LinphoneUtils.getCallErrorInfoToast(call)
                    showFormattedRedToastEvent.postValue(
                        Event(Pair(text, org.linphone.R.drawable.warning_circle))
                    )
                }
                else -> {
                }
            }

            previousCallState = currentState
        }

        @WorkerThread
        override fun onTransferStateChanged(core: Core, transfered: Call, state: Call.State) {
            Log.i(
                "$TAG Transferred call [${transfered.remoteAddress.asStringUriOnly()}] state changed [$state]"
            )
            if (state == Call.State.Connected) {
                val icon = org.linphone.R.drawable.phone_transfer
                showGreenToastEvent.postValue(
                    Event(Pair(org.linphone.R.string.call_transfer_successful_toast, icon))
                )
            }
        }

        @WorkerThread
        override fun onAudioDevicesListUpdated(core: Core) {
            Log.i("$TAG Available audio devices list was updated")
        }

        @WorkerThread
        override fun onFirstCallStarted(core: Core) {
            Log.i("$TAG First call started")
        }

        @WorkerThread
        override fun onLastCallEnded(core: Core) {
            Log.i("$TAG Last call ended")
            if (provisioningAfterCalls != null) {
                // after the call's own teardown (BYE answered, streams stopped)
                postOnCoreThreadDelayed({ applyProvisioningLeftForAfterCalls() }, 1000)
            }
            val currentCamera = core.videoDevice
            if (currentCamera != "FrontFacingCamera") {
                val frontFacing = core.videoDevicesList.find { it == "FrontFacingCamera" }
                if (frontFacing == null) {
                    Log.w("$TAG Failed to find [FrontFacingCamera] camera, doing nothing...")
                } else {
                    Log.i("$TAG Last call ended, setting [$frontFacing] as the default one")
                    core.videoDevice = frontFacing
                }
            }

            postOnMainThread {
                Log.i("$TAG Releasing proximity sensor if it was enabled")
                enableProximitySensor(false)
            }
        }

        @WorkerThread
        override fun onAuthenticationRequested(core: Core, authInfo: AuthInfo, method: AuthMethod) {
            when (method) {
                AuthMethod.Bearer -> {
                    if (authInfo.authorizationServer == null) {
                        Log.e(
                            "$TAG Authentication request using Bearer method but authorization server is null!"
                        )
                        core.abortAuthentication(null)
                        return
                    }

                    val serverUrl = authInfo.authorizationServer
                    val username = authInfo.username
                    if (!serverUrl.isNullOrEmpty()) {
                        Log.i(
                            "$TAG Authentication requested method is Bearer, starting Single Sign On activity with server URL [$serverUrl] and username [$username]"
                        )
                        bearerAuthInfoPendingPasswordUpdate = authInfo
                        bearerAuthenticationRequestedEvent.postValue(
                            Event(Pair(serverUrl, username))
                        )
                    } else {
                        Log.e(
                            "$TAG Authentication requested method is Bearer but no authorization server was found in auth info!"
                        )
                        core.abortAuthentication(null)
                    }
                }
                AuthMethod.HttpDigest -> {
                    if (authInfo.username == null || authInfo.domain == null || authInfo.realm == null) {
                        Log.e(
                            "$TAG Authentication request using Digest method but either username [${authInfo.username}], domain [${authInfo.domain}] or realm [${authInfo.realm}] is null!"
                        )
                        return
                    }

                    val accountFound = core.accountList.find {
                        it.params.identityAddress?.username == authInfo.username && it.params.identityAddress?.domain == authInfo.domain
                    }
                    if (accountFound == null) {
                        Log.w(
                            "$TAG Failed to find account matching auth info, aborting auth dialog"
                        )
                        return
                    }

                    val identity = "${authInfo.username}@${authInfo.domain}"
                    Log.i(
                        "$TAG Authentication requested method is HttpDigest, showing dialog asking user for password for identity [$identity]"
                    )
                    digestAuthInfoPendingPasswordUpdate = authInfo
                    digestAuthenticationRequestedEvent.postValue(Event(identity))
                }
                AuthMethod.Tls -> {
                    Log.w("$TAG Authentication requested method is TLS, not doing anything...")
                }
                else -> {
                    Log.w("$TAG Unexpected authentication request method [$method]")
                }
            }
        }

        @WorkerThread
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState?,
            message: String
        ) {
            val key = account.params.identityAddress?.asStringUriOnly().orEmpty()
            val previous = lastRegistrationStates.put(key, state)
            val isDefault = account == core.defaultAccount
            if (isDefault && state != RegistrationState.Ok && state != RegistrationState.Refreshing &&
                (previous == RegistrationState.Ok || previous == RegistrationState.Refreshing)
            ) {
                // The SDK stops the presence subscriptions and sends them all again at the next Ok, right after this
                // callback: hold the directory's back so they go out a few at a time instead
                contactsManager.onConnectionLost()
            }
            if (state == RegistrationState.Ok) {
                // Registered again after the connection was lost (proxy restart, network change): the server may
                // still send presence on the old subscriptions, which the SDK refuses, so busy lamps would stay
                // stale. Start the presence subscriptions over.
                if (key in hadRegistration &&
                    (previous == RegistrationState.Failed || previous == RegistrationState.Progress)
                ) {
                    contactsManager.restartPresenceSubscriptions(core, "Registered again after a lost connection")
                } else if (isDefault && previous != RegistrationState.Ok) {
                    contactsManager.onDefaultAccountRegistered()
                }
                hadRegistration.add(key)
                historySync.autoSync(core)
                // the PBX only takes a device name once the device is registered (409 before)
                RingPriorityDevice.sendNameIfNeeded(core, context)
                if (previous != RegistrationState.Ok && previous != RegistrationState.Refreshing) {
                    // Registered (first time in this run, or again after the connection was lost): leave the
                    // conversations the app gave up on, also the ones whose leave couldn't go out before
                    deleteAbandonedChatRooms(account)
                }
            }
        }

        @WorkerThread
        override fun onAccountAdded(core: Core, account: Account) {
            // Prevent this trigger when core is stopped/start in remote prov
            if (core.globalState != GlobalState.On) return

            Log.i(
                "$TAG New account configured: [${account.params.identityAddress?.asStringUriOnly()}]"
            )
            applyUsDialPlan(account)
            if (!account.params.isPushNotificationAvailable) {
//                if (!corePreferences.keepServiceAlive) {
//                    Log.w(
//                        "$TAG Newly added account (or the whole Core) doesn't support push notifications, enabling keep-alive foreground service..."
//                    )
//                    corePreferences.keepServiceAlive = true
//                    startKeepAliveService()
//                } else {
//                    Log.i(
//                        "$TAG Newly added account (or the whole Core) doesn't support push notifications but keep-alive foreground service is already enabled, nothing to do"
//                    )
//                }
                Log.i(
                    "$TAG Newly added account (or the whole Core) doesn't support push notifications. account.params.isPushNotificationAvailable=${account.params.isPushNotificationAvailable}, core.isPushNotificationAvailable=${core.isPushNotificationAvailable}"
                )
            }
        }

        @WorkerThread
        override fun onAccountRemoved(core: Core, account: Account) {
            if (core.globalState != GlobalState.On) return

            Log.i("$TAG Account [${account.params.identityAddress?.asStringUriOnly()}] removed, clearing auth request dialog if needed")
            if (account.findAuthInfo() == digestAuthInfoPendingPasswordUpdate) {
                Log.i("$TAG Removed account matches auth info pending password update, removing dialog")
                clearAuthenticationRequestDialogEvent.postValue(Event(true))
                digestAuthInfoPendingPasswordUpdate = null
            }

            if (core.defaultAccount == null || core.defaultAccount == account) {
                Log.w("$TAG Removed account was the default one, choosing another as default if possible")
                val newDefaultAccount = core.accountList.find {
                    it.params.isRegisterEnabled
                } ?: core.accountList.firstOrNull()
                if (newDefaultAccount == null) {
                    Log.e("$TAG Failed to find a new default account!")
                } else {
                    Log.i("$TAG New default account will be [${newDefaultAccount.params.identityAddress?.asStringUriOnly()}]")
                    // Delay changing default account to allow for other onAccountRemoved listeners to trigger first
                    postOnCoreThread {
                        core.defaultAccount = newDefaultAccount
                    }
                }
            }
        }
    }

    private var logcatEnabled: Boolean = corePreferences.printLogsInLogcat

    private var crashlyticsEnabled: Boolean = corePreferences.sendLogsToCrashlytics
    private var crashlyticsAvailable = BuildConfig.CRASHLYTICS_ENABLED

    private val loggingServiceListener = object : LoggingServiceListenerStub() {
        @WorkerThread
        override fun onLogMessageWritten(
            logService: LoggingService,
            domain: String,
            level: LogLevel,
            message: String
        ) {
            val redacted = PushTokenRedactor.redact(message)
            if (logcatEnabled) {
                when (level) {
                    LogLevel.Error -> android.util.Log.e(domain, redacted)
                    LogLevel.Warning -> android.util.Log.w(domain, redacted)
                    LogLevel.Message -> android.util.Log.i(domain, redacted)
                    LogLevel.Fatal -> android.util.Log.wtf(domain, redacted)
                    else -> android.util.Log.d(domain, redacted)
                }
            }
            if (crashlyticsAvailable && crashlyticsEnabled) {
                FirebaseCrashlytics.getInstance().log("[$domain] [${level.name}] $redacted")
            }
        }
    }

    private val proximitySensorListener = object : SensorEventListener {
        override fun onAccuracyChanged(
            sensor: Sensor?,
            accuracy: Int
        ) {
        }

        override fun onSensorChanged(event: SensorEvent?) {
            if (event?.sensor?.type == Sensor.TYPE_PROXIMITY) {
                if (event.values[0] == 0f) {
                    Log.i("$TAG Proximity sensor triggered, screen will turn off")
                } else {
                    Log.i("$TAG Proximity sensor released, screen will turn back on")
                }
            }
        }
    }

    init {
        (context as Application).registerActivityLifecycleCallbacks(activityMonitor)
    }

    @WorkerThread
    override fun run() {
        Log.i("$TAG Creating Core")
        Looper.prepare()

        if (BuildConfig.CRASHLYTICS_ENABLED) {
            Log.i("$TAG Crashlytics is enabled, registering logging service listener")
            try {
                FirebaseCrashlytics.getInstance()
                Factory.instance().loggingService.addListener(loggingServiceListener)
            } catch (e: Exception) {
                Log.e("$TAG Failed to instantiate Crashlytics: $e")
                crashlyticsEnabled = false
                crashlyticsAvailable = false
            }
        } else {
            Log.i("$TAG Crashlytics is disabled")
            crashlyticsAvailable = false
        }
        Log.i("=========================================")
        Log.i("==== Linphone-android information dump ====")
        val gitVersion = AppUtils.getString(org.linphone.R.string.linphone_app_version)
        val gitBranch = AppUtils.getString(org.linphone.R.string.linphone_app_branch)
        Log.i("VERSION=${BuildConfig.VERSION_NAME} / ${BuildConfig.VERSION_CODE} ($gitVersion from $gitBranch branch)")
        Log.i(
            "AN BUILD=${AppUtils.getString(org.linphone.R.string.an_build_number)} " +
                "${AppUtils.getString(org.linphone.R.string.an_git_tag)} " +
                "${AppUtils.getString(org.linphone.R.string.an_git_commit)} " +
                "[${AppUtils.getString(org.linphone.R.string.an_git_branch)}]"
        )
        Log.i("PACKAGE=${BuildConfig.APPLICATION_ID}")
        Log.i("BUILD TYPE=${BuildConfig.BUILD_TYPE}")
        Log.i("=========================================")

        val looper = Looper.myLooper() ?: return
        coreThread = Handler(looper)
        autoLogUploader = AutoLogUploader(context, coreThread)
        historySync = HistorySync(context)
        inboundDedupe = InboundMessageDedupe(context)

        val ownNetworkMonitor = corePreferences.config.getBool("app", "own_network_monitor", true)
        // Kept in the user config (the Core reads it again after remote provisioning); it must not be in
        // linphonerc_factory, whose values replace the user config's on every read. Older builds have
        // auto_net_state_mon=1 there, so going back to one restores the SDK monitor.
        corePreferences.config.setInt("sip", "auto_net_state_mon", if (ownNetworkMonitor) 0 else 1)
        // Before the Core reads the accounts, so the an-dev contact parameter never costs a REGISTER of its own
        RingPriorityDevice.writeDeviceClass(corePreferences.config, context)

        core = Factory.instance().createCoreWithConfig(corePreferences.config, context)
        // first of all listeners: a repeated copy is deleted before any other one counts or shows it
        core.addListener(inboundDedupe.listener)
        runReadyCallbacks()
        if (ownNetworkMonitor) {
            networkMonitor = NetworkReachabilityMonitor(context, core, coreThread)
        }
        core.isAutoIterateEnabled = true
        core.addListener(coreListener)
        voicemailCountWatcher.attach(core)
        PhoneReadNotices.recover(core)
        core.addListener(phoneNoticesListener)

        defaultAccountHasVideoConferenceFactoryUri = core.defaultAccount?.params?.audioVideoConferenceFactoryAddress != null

        coreThread.postDelayed({ startCore() }, 50)

        Looper.loop()
    }

    override fun quit(): Boolean {
        destroyCore()
        return super.quit()
    }

    override fun quitSafely(): Boolean {
        destroyCore()
        return super.quitSafely()
    }

    @AnyThread
    private fun sameProvisioningUri(a: String?, b: String?): Boolean {
        fun norm(u: String?): String {
            val t = u?.trim().orEmpty()
            if (t.isEmpty()) return ""
            val parsed = runCatching { android.net.Uri.parse(t).normalizeScheme() }.getOrNull()
                ?: return t.trimEnd('/')
            val host = parsed.host?.lowercase()
            val rebuilt = if (host != null) {
                parsed.buildUpon().encodedAuthority(
                parsed.encodedAuthority?.replace(parsed.host ?: "", host)
            ).build()
            } else {
                parsed
            }
            return rebuilt.toString().trimEnd('/')
        }
        return norm(a) == norm(b)
    }

    // A backup restored onto another phone (or a device-to-device transfer) brings the old phone's
    // [misc] uuid along, so both phones would register with the same +sip.instance and replace each other.
    // The uuid is tied to this device by a hash of ANDROID_ID, which differs per device (and per signing key
    // and user) but survives app updates; when it no longer matches, this install gets an id of its own.
    // The first run of this version only records the hash, so existing installs keep their identity.
    @WorkerThread
    private fun forgetRestoredInstanceId(core: Core) {
        val config = core.config
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
        }.getOrNull()
        if (androidId.isNullOrEmpty()) return
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(("an-instance|" + androidId).toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(32)
        val recorded = config.getString("app", "instance_device", null)
        if (recorded == digest) return
        if (!recorded.isNullOrEmpty()) {
            val own = java.util.UUID.randomUUID().toString()
            Log.w("$TAG Settings were restored from another device, using a new instance id [$own]")
            config.setString("app", "instance_uuid", own)
            config.setString("misc", "uuid", own)
        }
        config.setString("app", "instance_device", digest)
        config.sync()
    }

    // Our provisioning template used to give every device this same [misc] uuid, so every phone registered
    // with the same +sip.instance (and GRUU): two devices on one extension replaced each other. Replace it
    // with an id made once for this install, kept in [app] so a provisioning that still sends the shared one
    // can't make the device change identity on every launch. The Core reads [misc] uuid right after
    // GlobalState.Startup (linphone_core_before_start_apply_settings, 5.5.46) and never after provisioning,
    // including when remote provisioning restarts it.
    @WorkerThread
    private fun forgetSharedInstanceId(core: Core) {
        val sharedUuid = "317971da-65c4-419f-a0ca-69fe26523e2b"
        val config = core.config
        if (config.getString("misc", "uuid", null) != sharedUuid) return

        var own = config.getString("app", "instance_uuid", null)
        if (own.isNullOrEmpty() || own == sharedUuid) {
            own = java.util.UUID.randomUUID().toString()
            config.setString("app", "instance_uuid", own)
        }
        Log.w("$TAG [misc] uuid is the one our provisioning gave every device, using this install's own [$own]")
        config.setString("misc", "uuid", own)
        config.sync()
    }

    // A provisioning link belongs to one device row in FusionPBX, but people reuse one link on several phones,
    // and then every phone shares that row (its log upload, voicemail and file upload tokens). Send this
    // install's +sip.instance with every provisioning request, so the server can give each install its own row.
    // Runs at GlobalState.Startup, before the Core reads [misc] uuid and before remote provisioning starts.
    @WorkerThread
    private fun announceInstanceToProvisioning(core: Core) {
        val config = core.config
        var own = config.getString("misc", "uuid", null)?.removePrefix("urn:uuid:")
        if (own.isNullOrEmpty()) {
            own = java.util.UUID.randomUUID().toString()
            config.setString("misc", "uuid", own)
            config.setString("app", "instance_uuid", own)
        }
        // We set no other provisioning header, so clearing first keeps exactly one copy across launches
        core.clearProvisioningHeaders()
        core.addProvisioningHeader("X-AN-Instance", own)
        config.sync()
    }

    @WorkerThread
    fun startCore() {
        Log.i("$TAG Starting Core")

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, coreThread)

        // Accounts from the RC file exist before core.start(): calls made while remote provisioning runs need one
        ensureDefaultAccount(core)

        computeUserAgent()
        cleanUpLegacyChatRooms()
        runCatching {
            val dbPath = core.config.getString(
                "storage",
                "uri",
                "${context.filesDir.absolutePath}/linphone.db"
            ).orEmpty()
            val scheme = core.config.getString("app", "chat_peer_scheme", "sip").orEmpty().ifEmpty { "sip" }
            val result = ConversationAliasMerger.runForAndroid(context, dbPath, scheme)
            if (result.mergedRooms > 0 || result.renamedRooms > 0) {
                Log.i(
                    "$TAG ConversationAliasMerger merged=${result.mergedRooms} renamed=${result.renamedRooms} deduped=${result.dedupedMessages}"
                )
            } else if (result.skipped) {
                Log.i("$TAG ConversationAliasMerger skipped (${result.skipReason})")
            }
        }.onFailure {
            Log.e("$TAG ConversationAliasMerger failed (rolled back cleanly): $it")
        }
        // The directory list is checked off the core thread once the Core is On and synced only when it changed
        // (ContactsManager.syncDirectoryIfChanged): the SDK's own download at start parses every vCard each time
        core.config.setBool("misc", "fetch_contacts_vcard_list_at_startup", false)
        contactsManager.takeOverPresenceSwitch(core)
        Log.i("$TAG Core has been configured with user-agent [${core.userAgent}], starting it")
        keepTunnelModeAtStart(core)
        snapshotConfigForProvisioning()
        clearOwedPhoneNotices()
        core.start()
        networkMonitor?.start()
    }

    /**
     * Before every Core start: the Core sends each delivered notice the database still owes, and texts from phone
     * numbers owe none (PhoneNumberPeer.clearOwed).
     */
    @WorkerThread
    private fun clearOwedPhoneNotices() {
        runCatching {
            val dbPath = core.config.getString("storage", "uri", "${context.filesDir.absolutePath}/linphone.db").orEmpty()
            val file = java.io.File(dbPath)
            if (!file.exists() || file.length() == 0L) return
            val cleared = ConversationAliasMerger.AndroidSqliteDriver(dbPath).use { PhoneNumberPeer.clearOwed(it) }
            if (cleared > 0) Log.i("$TAG Cleared [$cleared] delivered/read notice(s) owed to phone numbers")
        }.onFailure {
            Log.e("$TAG Clearing notices owed to phone numbers failed: $it")
        }
    }

    /**
     * Before the Core starts: removes the conversations the app gave up on that the SDK kept, and moves the texts
     * of old 1-1 conversations on the group chat server to their number's basic conversation (LegacyRoomCleanup).
     * The emptied ones go in the abandoned list, deleted once their account registers (deleteAbandonedChatRooms).
     */
    @WorkerThread
    private fun cleanUpLegacyChatRooms() {
        runCatching {
            val dbPath = core.config.getString("storage", "uri", "${context.filesDir.absolutePath}/linphone.db").orEmpty()
            val file = java.io.File(dbPath)
            if (!file.exists() || file.length() == 0L) return
            val abandoned = AbandonedChatRooms.parse(
                core.config.getString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY, null)
            )
            val scheme = core.config.getString("app", "chat_peer_scheme", "sip").orEmpty().ifEmpty { "sip" }
            val started = SystemClock.elapsedRealtime()
            val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date())
            val config = core.config
            val section = AbandonedChatRooms.CONFIG_SECTION
            val tried = AbandonedChatRooms.parseKeys(config.getString(section, AbandonedChatRooms.CONFIG_KEY_LEAVE_TRIED, null))
            val startsUnregistered = config.getInt(section, AbandonedChatRooms.CONFIG_KEY_STARTS_UNREGISTERED, 0)
            // Removed from the database only once their leave was tried, so the server stops holding texts for them;
            // after GIVE_UP_STARTS starts in a row without registering, whatever their leave
            val giveUp = startsUnregistered >= AbandonedChatRooms.GIVE_UP_STARTS
            if (giveUp && abandoned.isNotEmpty()) {
                Log.w("$TAG [$startsUnregistered] starts without registering, abandoned conversations removed even if not left")
            }
            val result = ConversationAliasMerger.AndroidSqliteDriver(dbPath).use { db ->
                LegacyRoomCleanup.run(db, abandoned, scheme, now, if (giveUp) null else tried)
            }
            if (result.skipReason != null) {
                Log.w("$TAG Old group chat server conversations not checked (${result.skipReason})")
                return
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            if (result.deletedRooms > 0 || result.movedTexts > 0 || result.emptied.isNotEmpty()) {
                Log.i(
                    "$TAG Old group chat server conversations: [${result.deletedRooms}] removed, [${result.movedTexts}] text(s) of [${result.movedRooms}] moved to basic ones, [${result.emptied.size}] to delete, in [$elapsed] ms"
                )
            } else {
                Log.i("$TAG Old group chat server conversations: none, checked in [$elapsed] ms")
            }
            var changed = false
            val stored = config.getString(section, AbandonedChatRooms.CONFIG_KEY, null)
            val updated = AbandonedChatRooms.serialize(result.emptied).ifEmpty { null }
            if (updated != stored.takeUnless { it.isNullOrEmpty() }) {
                config.setString(section, AbandonedChatRooms.CONFIG_KEY, updated)
                changed = true
            }
            // Tried keys are kept only for the conversations still in the list
            val keys = result.emptied.mapTo(HashSet()) { it.key }
            val triedKept = tried.filter { it in keys }
            if (triedKept.size != tried.size) {
                val value = AbandonedChatRooms.serializeKeys(triedKept).takeIf { it.isNotEmpty() }
                config.setString(section, AbandonedChatRooms.CONFIG_KEY_LEAVE_TRIED, value)
                changed = true
            }
            // Counted until an account registers (deleteAbandonedChatRooms resets it)
            val starts = if (keys.isEmpty()) 0 else startsUnregistered + 1
            if (starts != startsUnregistered) {
                config.setInt(section, AbandonedChatRooms.CONFIG_KEY_STARTS_UNREGISTERED, starts)
                changed = true
            }
            if (changed) config.sync()
        }.onFailure {
            Log.e("$TAG Cleaning up old group chat server conversations failed (rolled back): $it")
        }
    }

    /**
     * Deletes [account]'s conversations in the abandoned list, which makes the app leave them on the group chat
     * server. Called when the account registers, so in each run once it can reach the server and again after a lost
     * connection: a leave that couldn't go out is tried again (a conversation the server still has keeps getting
     * texts held for it). One conversation per core thread task, so the screens being built aren't held up, and
     * at most 2 a second per account.
     */
    @WorkerThread
    private fun deleteAbandonedChatRooms(account: Account) {
        val entries = AbandonedChatRooms.parse(
            core.config.getString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY, null)
        )
        if (entries.isEmpty()) return
        if (core.config.getInt(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY_STARTS_UNREGISTERED, 0) != 0) {
            core.config.setInt(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY_STARTS_UNREGISTERED, 0)
            core.config.sync()
        }
        val accountLocal = AbandonedChatRooms.normalize(account.params.identityAddress?.asStringUriOnly() ?: return)
        // At most 2 leaves a second per account, also when it registers again while some are still waiting
        val now = SystemClock.uptimeMillis()
        var at = maxOf(now, nextLeaveAt[accountLocal] ?: 0L)
        var capped = 0
        for (entry in entries) {
            if (AbandonedChatRooms.normalize(entry.local) != accountLocal) continue
            if ((leaveAttempts[entry.key] ?: 0) >= MAX_LEAVE_ATTEMPTS) {
                capped++
                continue
            }
            coreThread.postDelayed({ deleteAbandonedChatRoom(entry) }, at - now)
            at += LEAVE_INTERVAL_MS
        }
        nextLeaveAt[accountLocal] = at
        if (capped > 0) Log.w("$TAG [$capped] abandoned conversation(s) not deleted again, tried [$MAX_LEAVE_ATTEMPTS] times")
    }

    @WorkerThread
    private fun deleteAbandonedChatRoom(entry: AbandonedChatRooms.Entry) {
        val room = LinphoneUtils.findChatRoomByAddresses(core, entry.local, entry.peer) ?: return
        val state = room.state
        if (state == ChatRoom.State.Deleted || state == ChatRoom.State.Terminated ||
            state == ChatRoom.State.TerminationPending
        ) {
            return
        }
        if (room.historySize > 0) {
            // A text came in since it was emptied (the server delivered one it held): deleting the conversation
            // would lose it, the next start moves it to the number's basic conversation first
            Log.w("$TAG Abandoned conversation [${LinphoneUtils.getConversationId(room)}] holds [${room.historySize}] text(s), left for the next start")
            return
        }
        val attempts = leaveAttempts[entry.key] ?: 0
        if (attempts >= MAX_LEAVE_ATTEMPTS) {
            Log.w("$TAG Abandoned conversation [${LinphoneUtils.getConversationId(room)}] not deleted again, tried [$attempts] times")
            return
        }
        // Only while the account is registered: a leave asked with the connection down is queued by the SDK and
        // goes out with the others when it comes back. The next registration asks for it again.
        val accountLocal = AbandonedChatRooms.normalize(entry.local)
        val accountState = core.accountList.firstOrNull {
            AbandonedChatRooms.normalize(it.params.identityAddress?.asStringUriOnly().orEmpty()) == accountLocal
        }?.state
        if (!core.isNetworkReachable || (accountState != RegistrationState.Ok && accountState != RegistrationState.Refreshing)) {
            Log.i("$TAG Abandoned conversation [${LinphoneUtils.getConversationId(room)}] not left now, account [$accountState]")
            return
        }
        // A task that ran late must not end up closer than LEAVE_INTERVAL_MS to the previous leave
        val sinceLast = SystemClock.uptimeMillis() - (lastLeaveAt[accountLocal] ?: 0L)
        if (sinceLast < LEAVE_INTERVAL_MS) {
            coreThread.postDelayed({ deleteAbandonedChatRoom(entry) }, LEAVE_INTERVAL_MS - sinceLast)
            return
        }
        lastLeaveAt[accountLocal] = SystemClock.uptimeMillis()
        leaveAttempts[entry.key] = attempts + 1
        Log.i(
            "$TAG Deleting abandoned conversation [${LinphoneUtils.getConversationId(room)}] (state [$state], attempt [${attempts + 1}])"
        )
        LinphoneUtils.markLeaveTried(entry.key)
        core.deleteChatRoom(room)
    }

    /**
     * Drops linphone.org list server and conference factory URIs (see [org.linphone.utils.UpstreamServiceUris])
     * from the config, every friend list and every account, unless an account is on linphone.org.
     */
    @WorkerThread
    private fun dropUpstreamServiceUris(core: Core) {
        val accountDomains = core.accountList.map { it.params.identityAddress?.domain }

        fun drop(domain: String?) = org.linphone.utils.UpstreamServiceUris.shouldDrop(domain, accountDomains)

        val rlsUri = core.config.getString("sip", "rls_uri", "").orEmpty()
        if (drop(org.linphone.utils.UpstreamServiceUris.sipUriDomain(rlsUri))) {
            Log.w("$TAG Removing upstream rls_uri [$rlsUri] from [sip] section")
            core.config.setString("sip", "rls_uri", "")
        }
        for (friendList in core.friendsLists) {
            val rls = friendList.rlsAddress ?: continue
            if (drop(rls.domain)) {
                Log.w("$TAG Removing upstream RLS URI [${rls.asStringUriOnly()}] from friend list [${friendList.displayName}]")
                friendList.rlsAddress = null
            }
        }
        for (account in core.accountList) {
            val params = account.params
            val chat = params.conferenceFactoryAddress
            val meetings = params.audioVideoConferenceFactoryAddress
            val dropChat = chat != null && drop(chat.domain)
            val dropMeetings = meetings != null && drop(meetings.domain)
            if (!dropChat && !dropMeetings) continue
            Log.w(
                "$TAG Removing upstream conference factories from account [${params.identityAddress?.asStringUriOnly()}]: chat [$dropChat] meetings [$dropMeetings]"
            )
            val clone = params.clone()
            if (dropChat) clone.conferenceFactoryAddress = null
            if (dropMeetings) clone.audioVideoConferenceFactoryAddress = null
            account.params = clone
        }
    }

    @WorkerThread
    fun onCoreStarted() {
        Log.i("$TAG Core started, updating configuration if required")
        runCatching {
            val dbPath = core.config.getString(
                "storage",
                "uri",
                "${context.filesDir.absolutePath}/linphone.db"
            ).orEmpty()
            // Core has opened the merged DB and loaded chat rooms; delete the short-lived backup.
            core.chatRooms
            ConversationAliasMerger.cleanupBackup(dbPath)
        }
        core.videoCodecPriorityPolicy = CodecPriorityPolicy.Auto

        // Set in the Core the list of directories from which it is allowed to delete a file related to a chat message
        val paths = arrayListOf<String>()
        if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            paths.add(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.absolutePath.orEmpty())
            paths.add(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)?.absolutePath.orEmpty())
            paths.add(context.getExternalFilesDir(Compatibility.getRecordingsDirectory())?.absolutePath.orEmpty())
        }
        paths.add(context.filesDir?.absolutePath.orEmpty())
        val pathsArray = arrayOfNulls<String>(paths.size)
        paths.toArray(pathsArray)
        core.chatMessageFilesDirectories = pathsArray
        for (path in paths) {
            Log.i("$TAG Adding path [$path] to list of directories from which Core is allowed to delete files from")
        }

        val currentVersion = BuildConfig.VERSION_CODE
        val oldVersion = corePreferences.linphoneConfigurationVersion
        Log.w("$TAG Current configuration version is [$oldVersion]")

        if (oldVersion < currentVersion) {
            Log.w("$TAG Migrating configuration to [$currentVersion]")

            if (oldVersion < 600000) { // 6.0.0 initial release
                configurationMigration5To6()
            } else if (oldVersion < 600004) { // 6.0.4
                disablePushNotificationsFromThirdPartySipAccounts()
            } else if (oldVersion < 600009) { // 6.0.9
                removePortFromSipIdentity()
            } else if (oldVersion < 602000) { // 6.2.0
                if (!core.isChatMessageFilesDeletionEnabled) {
                    core.isChatMessageFilesDeletionEnabled = true
                    Log.i("$TAG Core is allowed to automatically delete files from previously logged directories when a chat message is deleted")
                }

                val rlsUri = core.config.getString("sip", "rls_uri", "").orEmpty()
                if (rlsUri.isNotEmpty()) {
                    var accountOnDefaultDomainFound = false
                    for (account in core.accountList) {
                        if (account.params.identityAddress?.domain == corePreferences.defaultDomain) {
                            accountOnDefaultDomainFound = true
                            break
                        }
                    }
                    if (!accountOnDefaultDomainFound) {
                        Log.w("$TAG Removing rls_uri from [sip] section & all friend lists to prevent sending SUBSCRIBE")
                        core.config.setString("sip", "rls_uri", "")
                        for (friendList in core.friendsLists) {
                            if (friendList.rlsAddress != null) {
                                Log.i("$TAG Removing RLS URI from friend list [${friendList.displayName}]")
                                friendList.rlsAddress = null
                            }
                        }
                    } else {
                        Log.i("$TAG Keeping RLS URI as an account on the default domain has been found")
                    }
                }
            }

            // AN: check for updates against our server, as iOS does, never against stock Linphone
            // releases (which would offer AN users the Linphone app) (iOS #29 / #8)
            val updateServerUrl = corePreferences.checkForUpdateServerUrl
            val migratedUpdateUrl = org.linphone.utils.UpdateCheckUrlMigration.migrateIfLegacy(updateServerUrl)
            if (migratedUpdateUrl != null) {
                Log.i("$TAG Replacing update check server [$updateServerUrl] by Accelerate Networks one")
                corePreferences.checkForUpdateServerUrl = migratedUpdateUrl
            }

            corePreferences.linphoneConfigurationVersion = currentVersion
            Log.w(
                "$TAG Core configuration updated to version [${corePreferences.linphoneConfigurationVersion}]"
            )
        } else {
            Log.i("$TAG No configuration migration required")
        }

        // Logs only ever go to our own server (provisioning sets it); drop the upstream public one that
        // stock configs and older builds stored, which also hides Help > Upload logs until provisioned
        if (org.linphone.utils.AutoLogUploadPolicy.isUpstreamServer(core.logCollectionUploadServerUrl)) {
            Log.w("$TAG Removing the upstream logs sharing server URL")
            core.logCollectionUploadServerUrl = null
        }
        autoLogUploader.start(core)

        // Every start: provisioning restarts the core and the friends DB keeps its own copy
        dropUpstreamServiceUris(core)

        // Seed +6 dB mic gain default once for existing installs without overwriting user adjustments (#38)
        if (org.linphone.utils.AudioGainConfig.seedDefaultMicGainIfUnset(
                hasEntry = {
                    core.config.hasEntry(
                        org.linphone.utils.AudioGainConfig.SOUND_SECTION,
                        org.linphone.utils.AudioGainConfig.MIC_GAIN_KEY
                    ) != 0
                },
                setMicGain = { core.micGainDb = it }
            )
        ) {
            Log.i(
                "$TAG Seeded default mic_gain_db=[${org.linphone.utils.AudioGainConfig.DEFAULT_MIC_GAIN_DB}] dB"
            )
        }

        for (account in core.accountList) {
            applyUsDialPlan(account)
        }

        // Remote provisioning re-created the accounts and may have left no default (#2589)
        ensureDefaultAccount(core)

        contactsManager.initDirectoryPresenceActive(activityMonitor.isInForeground())
        contactsManager.onCoreStarted(core)
        telecomManager.onCoreStarted(core)
        notificationsManager.onCoreStarted(core, oldVersion < 600000) // Re-create channels when migrating from a non 6.0 version
        Log.i("$TAG Started contacts, telecom & notifications managers")

        if (corePreferences.keepServiceAlive) {
            if (activityMonitor.isInForeground() || corePreferences.autoStart) {
                Log.i("$TAG Keep alive service is enabled and either app is in foreground or auto start is enabled, starting it")
                startKeepAliveService()
            } else {
                Log.w("$TAG Keep alive service is enabled but auto start isn't and app is not in foreground, not starting it")
            }
        }

        val powerManager = context.getSystemService(POWER_SERVICE) as PowerManager
        if (!powerManager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            Log.w("$TAG PROXIMITY_SCREEN_OFF_WAKE_LOCK isn't supported on this device!")
        } else {
            proximityWakeLock = powerManager.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "${context.packageName};proximity_sensor"
            )
        }
    }

    @WorkerThread
    private fun onCoreStopped() {
        Log.w("$TAG Core is being shut down, notifying managers so they can remove their listeners and do some cleanup if needed")
        contactsManager.onCoreStopped(core)
        telecomManager.onCoreStopped(core)
        notificationsManager.onCoreStopped(core)
        tunnelMultipath.destroy()
        autoLogUploader.stop(core)
    }

    @WorkerThread
    private fun destroyCore() {
        if (!::core.isInitialized) {
            return
        }

        val state = core.globalState
        if (state != GlobalState.On) {
            Log.w("$TAG Core is in state [$state], do not continue destroy process")
            return
        }
        Log.w("$TAG Stopping Core and destroying context related objects")

        postOnMainThread {
            (context as Application).unregisterActivityLifecycleCallbacks(activityMonitor)
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)

        networkMonitor?.stop()
        relayController.stop()
        core.stop()

        // It's very unlikely the process will survive until the Core reaches GlobalStateOff sadly
        Log.w("$TAG Core has been shut down")
        exitProcess(0)
    }

    @AnyThread
    fun isReady(): Boolean {
        return ::core.isInitialized
    }

    private val readyLock = Any()
    private val readyCallbacks = ArrayList<() -> Unit>()

    /**
     * Runs [callback] on the main thread once the Core object exists ([isReady]): posted right away when it already
     * does. Use it instead of waiting for the Core on the main thread.
     */
    @AnyThread
    fun runWhenReady(@UiThread callback: () -> Unit) {
        synchronized(readyLock) {
            if (!isReady()) {
                readyCallbacks.add(callback)
                return
            }
        }
        postOnMainThread(callback)
    }

    @WorkerThread
    private fun runReadyCallbacks() {
        val callbacks = synchronized(readyLock) {
            ArrayList(readyCallbacks).also { readyCallbacks.clear() }
        }
        for (callback in callbacks) postOnMainThread(callback)
    }

    @AnyThread
    fun postOnCoreThread(
        @WorkerThread lambda: (core: Core) -> Unit
    ) {
        if (::coreThread.isInitialized) {
            coreThread.post {
                lambda.invoke(core)
            }
        } else {
            Log.e("$TAG Core's thread not initialized yet!")
        }
    }

    /** False until the Core's thread exists; posts before that are dropped. */
    @AnyThread
    fun isCoreThreadReady(): Boolean = ::coreThread.isInitialized

    @AnyThread
    fun postOnCoreThreadDelayed(
        @WorkerThread lambda: (core: Core) -> Unit,
        delay: Long
    ) {
        if (::coreThread.isInitialized) {
            coreThread.postDelayed({
                lambda.invoke(core)
            }, delay)
        } else {
            Log.e("$TAG Core's thread not initialized yet!")
        }
    }

    @AnyThread
    fun postOnCoreThreadWhenAvailableForHeavyTask(@WorkerThread lambda: (core: Core) -> Unit, name: String) {
        postOnCoreThread {
            if (core.callsNb >= 1) {
                Log.i("$TAG At least one call is active, wait until there is no more call before executing lambda [$name] (checking again in 1 sec)")
                coreContext.postOnCoreThreadDelayed({
                    postOnCoreThreadWhenAvailableForHeavyTask(lambda, name)
                }, 1000)
            } else {
                Log.i("$TAG No active call at the moment, executing lambda [$name] right now")
                lambda.invoke(core)
            }
        }
    }

    @AnyThread
    fun postOnMainThread(
        @UiThread lambda: () -> Unit
    ) {
        mainThread.post {
            lambda.invoke()
        }
    }

    @AnyThread
    fun postOnMainThreadDelayed(
        @UiThread lambda: () -> Unit,
        delay: Long
    ) {
        mainThread.postDelayed({
            lambda.invoke()
        }, delay)
    }

    @UiThread
    fun onForeground() {
        voicemailCountWatcher.setForeground(true)
        postOnCoreThread {
            voicemailCountWatcher.onForegroundChanged(core)

            // We can't rely on defaultAccount?.params?.isPublishEnabled
            // as it will be modified by the SDK when changing the presence status
            if (corePreferences.publishPresence) {
                Log.i("$TAG App is in foreground, PUBLISHING presence as Online")
                core.consolidatedPresence = ConsolidatedPresence.Online
            }

            if (corePreferences.keepServiceAlive && !keepAliveServiceStarted) {
                startKeepAliveService()
            }

            directoryPresencePauseGeneration++
            contactsManager.setDirectoryPresenceActive(true)
            historySync.autoSync(core)
        }
    }

    // Directory presence (busy lamps) pauses only after this long in the background, so a quick look at another
    // app does not unsubscribe and subscribe every watched extension again. Well under the SUBSCRIBE expiry
    // (sip/subscribe_expires, 600 s by default), so no refresh is due while it waits. Only when a foreground service
    // keeps the process running: otherwise Android cuts the app's network a few seconds after it leaves the
    // foreground, the subscriptions are then dropped without an unsubscribe, so it pauses at once (PresencePausePolicy)
    private val directoryPresenceBackgroundGraceMs = 60_000L
    private var directoryPresencePauseGeneration = 0

    // While any call exists, core.iterate() runs as often in the background as in the foreground.
    // At the 500 ms background rate the SIP stack fell behind a burst of NOTIFYs during a ringing call
    // and handled the caller's CANCEL ~20 s late, so the phone kept ringing a call that was gone.
    // The SDK reads this value when the app goes to the background and when its post-push fast mode ends.
    private var backgroundIterateDefaultMs = 0

    @WorkerThread
    private fun updateBackgroundIterateSchedule(core: Core) {
        if (backgroundIterateDefaultMs == 0) backgroundIterateDefaultMs = core.autoIterateBackgroundSchedule
        val wanted = if (core.callsNb > 0) core.autoIterateForegroundSchedule else backgroundIterateDefaultMs
        if (wanted > 0 && core.autoIterateBackgroundSchedule != wanted) {
            Log.i("$TAG Background core.iterate() schedule set to $wanted ms (${core.callsNb} call(s))")
            core.autoIterateBackgroundSchedule = wanted
        }
    }

    @UiThread
    fun onBackground() {
        voicemailCountWatcher.setForeground(false)
        postOnCoreThread {
            // Ends the voicemail count subscription at once (SUBSCRIBE with Expires 0)
            voicemailCountWatcher.onForegroundChanged(core)

            // We can't rely on defaultAccount?.params?.isPublishEnabled
            // as it will be modified by the SDK when changing the presence status
            if (corePreferences.publishPresence) {
                Log.i("$TAG App is in background, un-PUBLISHING presence info")
                // We don't use ConsolidatedPresence.Busy but Offline to do an unsubscribe,
                // Flexisip will handle the Busy status depending on other devices
                core.consolidatedPresence = ConsolidatedPresence.Offline
            }

            val generation = ++directoryPresencePauseGeneration
            val processInfo = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(processInfo)
            val pauseDelayMs = PresencePausePolicy.delayMs(processInfo.importance, directoryPresenceBackgroundGraceMs)
            if (pauseDelayMs == 0L) {
                Log.i(
                    "$TAG App in the background (process importance ${processInfo.importance}, no foreground service), pausing directory presence now"
                )
                contactsManager.setDirectoryPresenceActive(false, immediate = true)
                return@postOnCoreThread
            }
            postOnCoreThreadDelayed({
                if (generation == directoryPresencePauseGeneration) {
                    Log.i("$TAG App in the background for ${directoryPresenceBackgroundGraceMs / 1000} s, pausing directory presence")
                    contactsManager.setDirectoryPresenceActive(false)
                }
            }, directoryPresenceBackgroundGraceMs)
        }
    }

    /**
     * Writes [url] as the provisioning URI, to be fetched on the next Core start.
     * misc/config-uri is written before the fetch, so the previous value is
     * kept aside and restored if that fetch fails, otherwise a bad URL is retried on every start.
     * Returns false, and writes nothing, if liblinphone can't parse [url].
     */
    @WorkerThread
    fun setRemoteProvisioningUri(url: String): Boolean {
        val previous = core.provisioningUri
        // Armed before the URI is written so that it's never on disk without its rollback.
        // If an attempt is already pending, keep the URI from before it, the pending one isn't confirmed
        val armed = !corePreferences.provisioningRollbackPending
        if (armed) {
            corePreferences.provisioningRollbackUri = previous.orEmpty()
            corePreferences.provisioningRollbackPending = true
        }

        // The property setter drops the status; on -1 nothing is written, and restarting
        // would re-provision from the previous URI and report it as this one succeeding
        if (core.setProvisioningUri(url) != 0) {
            Log.e("$TAG liblinphone couldn't parse remote provisioning URI [$url], keeping [$previous]")
            if (armed) {
                clearProvisioningRollback()
            }
            showInvalidProvisioningUrlToast()
            return false
        }

        // Flush now, the process may well be killed while the fetch is in flight
        core.config.sync()
        Log.i(
            "$TAG Remote provisioning URI set to [$url] (rollback is [${corePreferences.provisioningRollbackUri}])"
        )
        return true
    }

    /**
     * Removes every SIP account and its credentials after an unrecoverable provisioning failure,
     * so the assistant is shown again (#45). Uses removeAccount, not removeAccountWithData: call
     * logs, conversations and meetings stay on the device and reappear if the same account is
     * provisioned again.
     */
    @WorkerThread
    private fun removeAccountsKeepingHistory(core: Core) {
        for (account in core.accountList) {
            val identity = account.params.identityAddress?.asStringUriOnly()
            val authInfo = account.findAuthInfo()
            if (authInfo != null) {
                core.removeAuthInfo(authInfo)
            }
            core.removeAccount(account)
            Log.w("$TAG Removed account [$identity] (history kept) after failed provisioning rollback")
        }
    }

    /**
     * Same as [setRemoteProvisioningUri], then restarts the Core to fetch it now.
     * Must not be called from inside a Core callback, as it stops the Core.
     * Returns false without restarting the Core if liblinphone can't parse [url].
     */
    @WorkerThread
    fun applyRemoteProvisioning(url: String): Boolean {
        if (!setRemoteProvisioningUri(url)) {
            return false
        }
        if (provisioningRestartPending) {
            // A QR code read twice, or a link opened while the previous one waits for its accounts to unregister:
            // the restart already on its way fetches the URI just written
            Log.i("$TAG A provisioning restart is already pending, it will fetch [$url]")
            return true
        }

        // Accounts allowed to use push are not unregistered when the Core stops (that would drop their push
        // binding), so a payload for another identity left the old one bound on the server, which then forked
        // calls and texts to a device that no longer has it for days. Unregister them first; the ones the
        // payload keeps register again once the Core is back on.
        val registered = core.accountList.filter {
            it.params.isRegisterEnabled && it.state == RegistrationState.Ok
        }
        if (registered.isEmpty()) {
            restartCoreForProvisioning()
            return true
        }
        corePreferences.provisioningUnregistered = registered.mapNotNull {
            it.params.identityAddress?.asStringUriOnly()
        }.joinToString("\n")
        // Disabling registration is written in the account's proxy_N section: a payload putting another identity
        // in that section without its own reg_sendregister would keep it disabled, so every identity known now is
        // saved too, and the ones the payload brings register as well
        corePreferences.provisioningKnownIdentities = core.accountList.mapNotNull {
            it.params.identityAddress?.asStringUriOnly()
        }.joinToString("\n")
        core.config.sync()
        // unregistered, the SDK would only stop refreshing them, then the restart drops them
        contactsManager.endDirectoryPresenceBeforeReset("Unregistering before remote provisioning")
        for (account in registered) {
            Log.i("$TAG Unregistering [${account.params.identityAddress?.asStringUriOnly()}] before remote provisioning")
            val params = account.params.clone()
            params.isRegisterEnabled = false
            account.params = params
        }
        provisioningRestartPending = true
        waitForUnregisterThenRestart(registered, SystemClock.elapsedRealtime() + PROVISIONING_UNREGISTER_WAIT_MS)
        return true
    }

    // Set while accounts unregister before a provisioning restart (core thread only)
    private var provisioningRestartPending = false

    // A provisioning link changed during a call (core thread only): applied once the last call is over
    private var provisioningAfterCalls: String? = null

    /**
     * Applies [url] like [applyRemoteProvisioning] (old accounts unregistered first), but only once no call is left:
     * the Core restart would end it. Saved right away, so a Core start before that (app killed) still fetches it.
     */
    @WorkerThread
    fun applyRemoteProvisioningAfterCalls(url: String) {
        if (core.callsNb == 0) {
            applyRemoteProvisioning(url)
            return
        }
        if (!setRemoteProvisioningUri(url)) return
        provisioningAfterCalls = url
    }

    @WorkerThread
    private fun applyProvisioningLeftForAfterCalls() {
        val url = provisioningAfterCalls ?: return
        if (core.callsNb > 0) return
        provisioningAfterCalls = null
        if (!sameProvisioningUri(core.provisioningUri, url)) {
            Log.i("$TAG Remote provisioning URI changed again since the call, not applying [$url]")
            return
        }
        Log.i("$TAG Last call ended, applying the remote provisioning URI [$url] changed during it")
        applyRemoteProvisioning(url)
    }

    @WorkerThread
    private fun waitForUnregisterThenRestart(accounts: List<Account>, deadline: Long) {
        val pending = accounts.filter {
            it.state == RegistrationState.Ok || it.state == RegistrationState.Progress ||
                it.state == RegistrationState.Refreshing
        }
        if (pending.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
            postOnCoreThreadDelayed({ waitForUnregisterThenRestart(accounts, deadline) }, 100)
            return
        }
        if (pending.isNotEmpty()) {
            Log.w("$TAG [${pending.size}] account(s) still not unregistered, restarting the Core anyway")
        } else {
            Log.i("$TAG Accounts unregistered, restarting the Core")
        }
        restartCoreForProvisioning()
    }

    /** The config before a remote provisioning fetch, to tell whether the fetch changed anything. */
    @WorkerThread
    private fun snapshotConfigForProvisioning() {
        val store = TunnelModeChoiceStore(core.config)
        if (TunnelModeChoice.recover(store)) {
            Log.w("$TAG Tunnel multipath held for an unfinished provisioning fetch put back")
        }
        configBeforeProvisioning = if (core.provisioningUri.isNullOrEmpty()) null else core.config.dump()
        if (configBeforeProvisioning != null && TunnelModeChoice.beforeFetch(store)) {
            core.config.sync()
            Log.i(
                "$TAG Tunnel mode [${TunnelModeChoice.userMode(store)}] was chosen in Settings, it stays unless provisioning sends the tunnel rollback"
            )
        }
    }

    /** The tunnel mode chosen in Settings, if the config lost it (a fetch whose result never came). */
    @WorkerThread
    private fun keepTunnelModeAtStart(core: Core) {
        val user = TunnelModeChoice.userMode(TunnelModeChoiceStore(core.config)) ?: return
        if (!core.tunnelAvailable()) return
        val tunnel = core.tunnel ?: return
        val current = TunnelModeChoice.modeOf(tunnel.mode.ordinal)
        if (current == user) return
        Log.i("$TAG Tunnel mode [$current] in config, setting [$user] chosen in Settings back")
        tunnel.mode = Tunnel.Mode.fromInt(TunnelModeChoice.indexOf(user))
    }

    /** Puts the tunnel mode chosen in Settings back over a provisioned one, unless the fetch sent the rollback. */
    @WorkerThread
    private fun keepTunnelModeAfterProvisioning(core: Core, applied: Boolean) {
        when (val outcome = TunnelModeChoice.afterFetch(TunnelModeChoiceStore(core.config), applied)) {
            is TunnelModeChoice.Outcome.Kept -> Log.i(
                "$TAG Tunnel mode [${outcome.user}] chosen in Settings kept, provisioning had set [${outcome.provisioned}]"
            )
            is TunnelModeChoice.Outcome.RolledBack -> Log.w(
                "$TAG Provisioning sent the tunnel rollback (an_multipath=off): tunnel mode [${outcome.dropped}] chosen in Settings dropped, the provisioned mode applies"
            )
            TunnelModeChoice.Outcome.Unchanged -> {}
        }
        core.config.sync()
    }

    @WorkerThread
    private fun restartCoreForProvisioning() {
        provisioningRestartPending = false
        Log.i("$TAG Restarting Core to fetch remote provisioning")
        core.stop()
        snapshotConfigForProvisioning()
        clearOwedPhoneNotices()
        core.start()
    }

    /** After a provisioning restart: accounts unregistered for it that the payload kept register again. */
    @WorkerThread
    private fun registerAgainAfterProvisioning(core: Core) {
        val identities = corePreferences.provisioningUnregistered
        if (identities.isEmpty()) return
        val wanted = identities.split("\n").toSet()
        val known = corePreferences.provisioningKnownIdentities.split("\n").filter { it.isNotEmpty() }.toSet()
        corePreferences.provisioningUnregistered = ""
        corePreferences.provisioningKnownIdentities = ""
        for (account in core.accountList) {
            val identity = account.params.identityAddress?.asStringUriOnly() ?: continue
            // kept identities we unregistered, and identities the payload brought (possibly in a section that
            // still holds the disabled registration of the one it replaced); an account whose registration was
            // already off before stays off
            val isNew = identity !in known
            if ((identity in wanted || isNew) && !account.params.isRegisterEnabled) {
                Log.i(
                    "$TAG [$identity] ${if (isNew) "came with" else "is still there after"} remote provisioning, enabling its registration"
                )
                val params = account.params.clone()
                params.isRegisterEnabled = true
                account.params = params
            }
        }
        core.config.sync()
    }

    @WorkerThread
    fun disableRemoteProvisioning() {
        Log.i("$TAG Disabling remote provisioning")
        // Passing null disables remote provisioning, an empty string would throw
        core.provisioningUri = null
        // Nothing will be fetched anymore, so nothing to roll back to
        clearProvisioningRollback()
    }

    @AnyThread
    fun showInvalidProvisioningUrlToast() {
        showRedToastEvent.postValue(
            Event(
                Pair(
                    org.linphone.R.string.remote_provisioning_failed_bad_uri_toast,
                    org.linphone.R.drawable.warning_circle
                )
            )
        )
    }

    @WorkerThread
    private fun clearProvisioningRollback() {
        corePreferences.provisioningRollbackPending = false
        corePreferences.provisioningRollbackUri = ""
        core.config.sync()
    }

    @WorkerThread
    fun updateAuthInfo(password: String) {
        val authInfo = digestAuthInfoPendingPasswordUpdate
        if (authInfo != null) {
            Log.i(
                "$TAG Updating password for username [${authInfo.username}] using auth info [$authInfo]"
            )
            authInfo.password = password
            core.addAuthInfo(authInfo)
            digestAuthInfoPendingPasswordUpdate = null
            core.refreshRegisters()
        } else {
            Log.e("$TAG No pending auth info for digest authentication!")
        }
    }

    @AnyThread
    fun abortBearerAuthIfAny() {
        coreContext.postOnCoreThread { core ->
            if (bearerAuthInfoPendingPasswordUpdate != null) {
                Log.e("$TAG Aborting bearer authentication")
                core.abortAuthentication(bearerAuthInfoPendingPasswordUpdate)
            }
        }
    }

    @WorkerThread
    fun isAddressMyself(address: Address): Boolean {
        val found = core.accountList.find {
            it.params.identityAddress?.weakEqual(address) == true
        }
        return found != null
    }

    @WorkerThread
    fun clearFilesToExportToNativeGallery() {
        filesToExportToNativeMediaGallery.clear()
    }

    @WorkerThread
    fun startAudioCall(
        address: Address,
        forceZRTP: Boolean = false,
        localAddress: Address? = null,
        skipNetworkReachabilityTest: Boolean = false
    ) {
        val params = core.createCallParams(null)
        params?.isVideoEnabled = false
        startCall(address, params, forceZRTP, localAddress, skipNetworkReachabilityTest)
    }

    @WorkerThread
    fun startVideoCall(
        address: Address,
        forceZRTP: Boolean = false,
        localAddress: Address? = null,
        skipNetworkReachabilityTest: Boolean = false
    ) {
        val params = core.createCallParams(null)
        params?.isVideoEnabled = true
        params?.videoDirection = MediaDirection.SendRecv
        startCall(address, params, forceZRTP, localAddress, skipNetworkReachabilityTest)
    }

    @WorkerThread
    fun startCall(
        address: Address,
        callParams: CallParams? = null,
        forceZRTP: Boolean = false,
        localAddress: Address? = null,
        skipNetworkReachabilityTest: Boolean = false
    ) {
        if (!skipNetworkReachabilityTest && !core.isNetworkReachable) {
            Log.e("$TAG Network unreachable, abort outgoing call")
            return
        }

        val currentCall = core.currentCall
        if (currentCall != null) {
            Log.w(
                "$TAG Found current call [${currentCall.remoteAddress.asStringUriOnly()}], pausing it first"
            )
            currentCall.pause()
        }

        val params = callParams ?: core.createCallParams(null)
        if (params == null) {
            val call = core.inviteAddress(address)
            Log.w("$TAG Starting call $call without params")
            return
        }

        if (forceZRTP) {
            params.mediaEncryption = MediaEncryption.ZRTP
        }

        params.recordFile = LinphoneUtils.getRecordingFilePathForAddress(address)

        if (localAddress != null) {
            val account = core.accountList.find { account ->
                account.params.identityAddress?.weakEqual(localAddress) == true
            }
            if (account != null) {
                params.account = account
                Log.i(
                    "$TAG Using account matching address ${localAddress.asStringUriOnly()} as From"
                )
            } else {
                val defaultAccount = core.defaultAccount
                params.account = defaultAccount
                Log.e(
                    "$TAG Failed to find account matching address ${localAddress.asStringUriOnly()}, using default one [${defaultAccount?.params?.identityAddress?.asStringUriOnly()}]"
                )
            }
        } else {
            val defaultAccount = core.defaultAccount
            params.account = defaultAccount
            Log.i("$TAG No local address given, using default account [${defaultAccount?.params?.identityAddress?.asStringUriOnly()}]")
        }

        val username = address.username.orEmpty()
        val domain = address.domain.orEmpty()
        val account = params.account ?: core.defaultAccount
        if (account != null && Compatibility.isIpAddress(domain)) {
            Log.i("$TAG SIP URI [${address.asStringUriOnly()}] seems to have an IP address as domain")
            if (username.isNotEmpty() && (username.startsWith("+") || username.isDigitsOnly())) {
                val identityDomain = account.params.identityAddress?.domain
                Log.w("$TAG Username [$username] looks like a phone number, replacing domain [$domain] by the local account one [$identityDomain]")
                if (identityDomain != null) {
                    val newAddress = address.clone()
                    newAddress.domain = identityDomain

                    val call = core.inviteAddressWithParams(newAddress, params)
                    if (call == null) {
                        onOutgoingCallRefused(newAddress)
                    } else {
                        Log.i("$TAG Starting call to [${newAddress.asStringUriOnly()}]")
                    }
                    return
                }
            }
        }

        val call = core.inviteAddressWithParams(address, params)
        if (call == null) {
            onOutgoingCallRefused(address)
        } else {
            Log.i("$TAG Starting call to [${address.asStringUriOnly()}]")
        }
    }

    /**
     * The core refused to create the call (most often: another call is still ringing). Without
     * this, tapping call silently did nothing (an-mobile-ios#58, same on Android).
     */
    @WorkerThread
    private fun onOutgoingCallRefused(address: Address) {
        Log.e("$TAG Core refused to start a call to [${address.asStringUriOnly()}]")
        showRedToastEvent.postValue(
            Event(
                Pair(
                    org.linphone.R.string.call_outgoing_refused_toast,
                    org.linphone.R.drawable.warning_circle
                )
            )
        )
    }

    @WorkerThread
    fun switchCamera() {
        val currentDevice = core.videoDevice
        Log.i("$TAG Current camera device is $currentDevice")

        for (camera in core.videoDevicesList) {
            if (camera != currentDevice && camera != "StaticImage: Static picture") {
                Log.i("$TAG New camera device will be $camera")
                core.videoDevice = camera
                break
            }
        }

        val call = core.currentCall
        if (call == null) {
            Log.w("$TAG Switching camera while not in call")
            return
        }
        call.update(null)
    }

    @WorkerThread
    fun showSwitchCameraButton(): Boolean {
        return core.isVideoCaptureEnabled && core.videoDevicesList.size > 2 // Count StaticImage camera
    }

    @WorkerThread
    fun answerCall(call: Call, autoAnswer: Boolean = false) {
        Log.i(
            "$TAG Answering call with remote address [${call.remoteAddress.asStringUriOnly()}] and to address [${call.toAddress.asStringUriOnly()}]"
        )
        val params = core.createCallParams(call)
        if (params == null) {
            Log.w("$TAG Answering call without params!")
            call.accept()
            return
        }

        params.recordFile = LinphoneUtils.getRecordingFilePathForAddress(call.remoteAddress)

        /*if (LinphoneUtils.checkIfNetworkHasLowBandwidth(context)) {
            Log.w("$TAG Enabling low bandwidth mode!")
            params.isLowBandwidthEnabled = true
        }*/

        if (call.callLog.wasConference()) {
            // Prevent incoming group call to start in audio only layout
            // Do the same as the conference waiting room
            params.isVideoEnabled = true
            params.videoDirection = if (core.videoActivationPolicy.automaticallyInitiate) MediaDirection.SendRecv else MediaDirection.RecvOnly
            Log.i(
                "$TAG Enabling video on call params to prevent audio-only layout when answering"
            )
        } else if (autoAnswer) {
            val videoBothWays = corePreferences.autoAnswerVideoCallsWithVideoDirectionSendReceive
            if (videoBothWays) {
                Log.i("$TAG Call is being auto-answered, requesting video in both ways according to user setting")
                params.videoDirection = MediaDirection.SendRecv
            }
        }

        call.acceptWithParams(params)
    }

    @WorkerThread
    fun terminateCall(call: Call) {
        val conference = call.conference
        if (conference != null) {
            Log.i("$TAG Terminating conference [${call.remoteAddress.asStringUriOnly()}]")
            conference.terminate()
        } else {
            if (call.dir == Call.Dir.Incoming && LinphoneUtils.isCallIncoming(call.state)) {
                val reason = if (call.core.callsNb > 1) Reason.Busy else Reason.Declined
                Log.i(
                    "$TAG Declining call [${call.remoteAddress.asStringUriOnly()}] with reason [$reason]"
                )
                call.decline(reason)
            } else {
                Log.i("$TAG Terminating call [${call.remoteAddress.asStringUriOnly()}]")
                call.terminate()
            }
        }
    }

    @UiThread
    fun showCallActivity() {
        Log.i("$TAG Starting Call activity")
        val intent = LinphoneUtils.getCallActivityIntent(context)
        val options = Compatibility.getPendingIntentActivityOptions(true)
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            options.toBundle()
        )

        val senderOptions = Compatibility.getPendingIntentActivityOptions(false)
        Compatibility.sendPendingIntent(pendingIntent, senderOptions.toBundle())
    }

    @WorkerThread
    fun startKeepAliveService() {
        if (keepAliveServiceStarted) {
            Log.w("$TAG Keep alive service already started, skipping")
        }

        val serviceIntent = Intent(Intent.ACTION_MAIN).setClass(
            context,
            CoreKeepAliveThirdPartyAccountsService::class.java
        )
        Log.i("$TAG Starting Keep alive for third party accounts Service")
        try {
            context.startService(serviceIntent)
            keepAliveServiceStarted = true
        } catch (e: Exception) {
            Log.e("$TAG Failed to start keep alive service: $e")
        }
    }

    @WorkerThread
    fun stopKeepAliveService() {
        val serviceIntent = Intent(Intent.ACTION_MAIN).setClass(
            context,
            CoreKeepAliveThirdPartyAccountsService::class.java
        )
        Log.i(
            "$TAG Stopping Keep alive for third party accounts Service"
        )
        context.stopService(serviceIntent)
        keepAliveServiceStarted = false
    }

    @WorkerThread
    fun computeUserAgent() {
        val savedDeviceName = corePreferences.deviceName
        val deviceName = if (savedDeviceName.isEmpty()) {
            Log.i("$TAG Device name not fetched yet, doing it now")
            AppUtils.getDeviceName(context)
        } else if (savedDeviceName.contains("'")) {
            // Some VoIP providers such as voip.ms seem to not like apostrophe in user-agent
            // https://github.com/BelledonneCommunications/linphone-android/issues/2287
            Log.i("$TAG Found an apostrophe in device name, removing it")
            savedDeviceName.replace("'", "")
        } else {
            savedDeviceName
        }
        if (savedDeviceName != deviceName) {
            corePreferences.deviceName = deviceName
        }
        Log.i("$TAG Device name for user-agent is [$deviceName]")

        val appName = context.getString(org.linphone.R.string.app_name)
        val androidVersion = BuildConfig.VERSION_NAME
        val buildNumber = context.getString(org.linphone.R.string.an_build_number)
        val gitTag = context.getString(org.linphone.R.string.an_git_tag)
        // tablets say so ("an-dev/tablet"), for "Ring first on" on the PBX
        val deviceToken = RingPriority.userAgentToken(RingPriorityDevice.deviceClass(context))
        val userAgent = "${appName}Android/$androidVersion.$buildNumber+$gitTag ($deviceName)$deviceToken LinphoneSDK"
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        val sdkUserAgent = "$sdkVersion ($sdkBranch)"
        core.setUserAgent(userAgent, sdkUserAgent)
    }

    @WorkerThread
    private fun removePortFromSipIdentity() {
        for (account in core.accountList) {
            val params = account.params
            val identity = params.identityAddress
            if (identity != null && identity.port != 0) {
                val clone = params.clone()
                val newIdentity = identity.clone()
                newIdentity.port = 0
                clone.identityAddress = newIdentity
                Log.w("$TAG Found account with identity address [${identity.asStringUriOnly()}] that contains port information in domain, removing port information in new identity [${newIdentity.asStringUriOnly()}]")
                account.params = clone
            }
        }
    }

    // Without a default account a number typed on the keypad isn't called
    @WorkerThread
    private fun ensureDefaultAccount(core: Core) {
        if (core.defaultAccount != null) return
        val accounts = core.accountList
        if (accounts.isEmpty()) {
            Log.w("$TAG No default account and the accounts list is empty")
            return
        }
        val account = accounts.firstOrNull { it.params.isRegisterEnabled } ?: accounts.first()
        Log.w(
            "$TAG No default account set but accounts list isn't empty, using [${account.params.identityAddress?.asStringUriOnly()}]"
        )
        core.defaultAccount = account
    }

    @WorkerThread
    private fun applyUsDialPlan(account: Account) {
        val params = account.params
        if (!params.internationalPrefix.isNullOrEmpty()) return

        val clone = params.clone()
        clone.internationalPrefix = "1"
        clone.internationalPrefixIsoCountryCode = "US"
        Log.i("$TAG Setting international prefix [1](US) on account [${params.identityAddress?.asStringUriOnly()}]")
        account.params = clone
    }

    @WorkerThread
    private fun disablePushNotificationsFromThirdPartySipAccounts() {
        for (account in core.accountList) {
            val params = account.params
            val pushAvailableForDomain = params.identityAddress?.domain in corePreferences.pushNotificationCompatibleDomains
            if (!pushAvailableForDomain && params.pushNotificationAllowed) {
                val clone = params.clone()
                clone.pushNotificationAllowed = false
                Log.w("$TAG Updating account [${params.identityAddress?.asStringUriOnly()}] params to disable push notifications, they won't work and may cause issues when used with UDP transport protocol")
                account.params = clone
            }
        }
    }

    @WorkerThread
    private fun configurationMigration5To6() {
        val policy = core.videoActivationPolicy.clone()
        policy.automaticallyInitiate = false
        policy.automaticallyAccept = true
        policy.automaticallyAcceptDirection = MediaDirection.RecvOnly
        core.videoActivationPolicy = policy
        Log.i(
            "$TAG Updated video activation policy to disable auto initiate, enable auto accept with media direction RecvOnly"
        )

        core.isFecEnabled = true
        Log.i("$TAG Video FEC has been enabled")

        core.config.setBool("magic_search", "return_empty_friends", true)
        Log.i("$TAG Showing 'empty' friends enabled")

        if (corePreferences.isDefaultDomainLinphoneOrg && LinphoneUtils.getDefaultAccount()?.params?.domain == corePreferences.defaultDomain) {
            corePreferences.contactsFilter = corePreferences.defaultDomain
            Log.i(
                "$TAG Setting default contacts list filter to [${corePreferences.contactsFilter}]"
            )
        }

        for (account in core.accountList) {
            val params = account.params
            if (params.identityAddress?.domain == corePreferences.defaultDomain && params.limeAlgo.isNullOrEmpty()) {
                val clone = params.clone()
                clone.limeAlgo = "c25519"
                Log.i("$TAG Updating account [${params.identityAddress?.asStringUriOnly()}] params to use LIME algo c25519")
                account.params = clone
            }
        }

        Log.i("$TAG Making sure both RFC2833 & SIP INFO are enabled for DTMFs")
        core.useRfc2833ForDtmf = true
        core.useInfoForDtmf = true

        // Add that flag back, was disabled for a time during dev process
        Log.i("$TAG Enabling hiding empty chat rooms")
        core.config.setBool("misc", "hide_empty_chat_rooms", true)

        // Replace old URLs by new ones
        if (core.fileTransferServer == "https://www.linphone.org:444/lft.php") {
            core.fileTransferServer = "https://files.linphone.org/http-file-transfer-server/hft.php"
        }

        Log.i("$TAG IMDN threshold set to 1 (meaning only sender will receive delivery & read notifications)")
        core.imdnToEverybodyThreshold = 1

        Log.i("$TAG Removing previous grammar files (without .belr extension)")
        corePreferences.clearPreviousGrammars()
    }

    @WorkerThread
    fun isCrashlyticsAvailable(): Boolean {
        return crashlyticsAvailable
    }

    @WorkerThread
    fun updateLogcatEnabledSetting(enabled: Boolean) {
        logcatEnabled = enabled
    }

    @WorkerThread
    fun updateCrashlyticsEnabledSetting(enabled: Boolean) {
        crashlyticsEnabled = enabled
    }

    @UiThread
    fun enableProximitySensor(enable: Boolean) {
        if (enable && !corePreferences.useProximitySensor) {
            Log.w("$TAG App tried to enable proximity sensor but it's been disabled in settings, doing nothing")
            return
        }

        if (::proximityWakeLock.isInitialized) {
            if (enable && !proximityWakeLock.isHeld) {
                Log.i("$TAG Acquiring proximity sensor wake lock for 2 hours")
                proximityWakeLock.acquire(7200 * 1000L) // 2 hours

                val sensorManager = context.getSystemService(SENSOR_SERVICE) as SensorManager
                val proximity = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
                val added = sensorManager.registerListener(proximitySensorListener, proximity, SensorManager.SENSOR_DELAY_NORMAL)
                if (!added) {
                    Log.e("$TAG Failed to add proximity sensor listener!")
                }
            } else if (!enable && proximityWakeLock.isHeld) {
                Log.i("$TAG Releasing proximity sensor wake lock")
                val sensorManager = context.getSystemService(SENSOR_SERVICE) as SensorManager
                sensorManager.unregisterListener(proximitySensorListener)

                proximityWakeLock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            }
        }
    }

    fun setBackCamera(): Boolean {
        val list = core.videoDevicesList
        for (camera in list) {
            if (camera.contains("Back")) {
                Log.i("$TAG Found back facing camera [$camera], using it")
                coreContext.core.videoDevice = camera
                return true
            }
        }
        Log.i("$TAG Back camera wasn't found in [${list.size}] detected video devices")
        return false
    }

    fun setFrontCamera(): Boolean {
        val list = core.videoDevicesList
        for (camera in list) {
            if (camera.contains("Front")) {
                Log.i("$TAG Found front facing camera [$camera], using it")
                coreContext.core.videoDevice = camera
                return true
            }
        }
        Log.i("$TAG Front camera wasn't found in [${list.size}] detected video devices")
        return false
    }
}
