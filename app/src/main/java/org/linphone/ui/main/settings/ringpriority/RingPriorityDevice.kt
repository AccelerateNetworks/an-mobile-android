/*
 * Copyright (c) 2026 Accelerate Networks.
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
package org.linphone.ui.main.settings.ringpriority

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.annotation.WorkerThread
import java.util.concurrent.atomic.AtomicBoolean
import org.linphone.BuildConfig
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.GlobalState
import org.linphone.core.tools.Log

/** What this device tells the PBX about itself: its class (an-dev contact parameter) and its friendly name. */
object RingPriorityDevice {
    private const val TAG = "[Ring Priority]"
    private val PROXY_SECTION = Regex("^proxy_[0-9]+$")
    private val sending = AtomicBoolean(false)

    // a refused or failed send is tried again at most every 10 minutes (registration refreshes call this often)
    private const val RETRY_MS = 10 * 60 * 1000L

    @Volatile private var lastFailure = 0L

    @WorkerThread
    fun api(config: Config): RingPriorityApi? = RingPriorityApi.from(
        config.getString("app", RingPriorityApi.URL_KEY, ""),
        config.getString("app", RingPriorityApi.TOKEN_KEY, ""),
        BuildConfig.DEBUG
    )

    /** This install's +sip.instance id, without urn:uuid: and <>. */
    @WorkerThread
    fun instanceId(config: Config): String? {
        val raw = config.getString("misc", "uuid", null) ?: return null
        val id = raw.trim().removePrefix("<").removeSuffix(">").removePrefix("urn:uuid:").lowercase()
        return id.takeIf { RingPriority.isValidDeviceId(it) }
    }

    /** The name the user gave the device in Android settings, else its model. */
    fun friendlyName(context: Context): String {
        val set = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        }
        return RingPriority.normalizeName(set.orEmpty()).ifEmpty { RingPriority.normalizeName(Build.MODEL.orEmpty()) }
    }

    fun deviceClass(context: Context): String =
        RingPriority.deviceClassForSmallestWidth(context.applicationContext.resources.configuration.smallestScreenWidthDp)

    /**
     * Puts an-dev=phone|tablet in the contact header parameters of every account section, so the PBX can tell a
     * tablet from a phone. Written into the configuration at start-up, before the accounts are read, so it never
     * causes a REGISTER of its own. Other contact parameters are kept.
     */
    @WorkerThread
    fun writeDeviceClass(config: Config, context: Context) {
        val cls = deviceClass(context)
        var changed = 0
        for (section in config.sectionsNamesList) {
            if (!PROXY_SECTION.matches(section)) continue
            val existing = config.getString(section, "contact_parameters", "").orEmpty()
            val merged = RingPriority.contactParametersWithDevice(existing, cls)
            if (merged != existing) {
                config.setString(section, "contact_parameters", merged)
                changed++
            }
        }
        if (changed > 0) {
            Log.i("$TAG an-dev=$cls written to [$changed] account section(s)")
            config.sync()
        }
    }

    /**
     * Accounts created after start-up (a provisioning that adds one) get the parameter here. Only accounts that
     * miss it are touched, so an account that already has it never sends an extra REGISTER.
     */
    @WorkerThread
    fun applyDeviceClass(core: Core, context: Context) {
        val cls = deviceClass(context)
        for (account in core.accountList) {
            val params = account.params
            val existing = params.contactParameters.orEmpty()
            val merged = RingPriority.contactParametersWithDevice(existing, cls)
            if (merged == existing) continue
            val clone = params.clone()
            clone.contactParameters = merged
            account.params = clone
            Log.i(
                "$TAG an-dev=$cls added to account [${params.identityAddress?.asStringUriOnly()}] after start-up"
            )
        }
    }

    /**
     * Sends this device's name to the PBX once (again only if the id, name or URL change), after a registration
     * succeeds: the PBX refuses it (409) until it sees the device registered. Never blocks.
     */
    @WorkerThread
    fun sendNameIfNeeded(core: Core, context: Context, force: Boolean = false) {
        if (core.globalState != GlobalState.On) return
        val config = core.config
        val api = api(config) ?: return
        val id = instanceId(config) ?: return
        val name = friendlyName(context)
        if (name.isEmpty()) return
        val marker = api.nameMarker(id, name)
        if (config.getString("app", RingPriorityApi.NAME_SENT_KEY, "") == marker) return
        if (!force && System.currentTimeMillis() - lastFailure < RETRY_MS) return
        if (!sending.compareAndSet(false, true)) return
        Thread({
            try {
                api.putName(id, name)
                coreContext.postOnCoreThread { c ->
                    c.config.setString("app", RingPriorityApi.NAME_SENT_KEY, marker)
                    c.config.sync()
                }
                Log.i("$TAG Device name sent")
            } catch (e: Exception) {
                lastFailure = System.currentTimeMillis()
                // class and HTTP code only; tried again after the next registration (10 min apart) or from Settings
                Log.w("$TAG Device name not sent: ${e.javaClass.simpleName} ${(e as? RingPriorityApi.ApiException)?.code ?: 0}")
            } finally {
                sending.set(false)
            }
        }, "RingPriorityName").start()
    }
}
