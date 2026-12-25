/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
package org.linphone.ui.call.fragment

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.annotation.UiThread
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.linphone.R
import org.linphone.ui.call.viewmodel.CurrentCallViewModel
import org.linphone.utils.IncomingCallQuickReplyHelper
import org.linphone.utils.showKeyboard

@UiThread
class IncomingCallQuickReplyDialogFragment : BottomSheetDialogFragment() {
    companion object {
        const val TAG = "IncomingCallQuickReplyDialogFragment"
        private const val ARG_CALL_KEY = "call_key"
        private const val ARG_REPLIES = "replies"
        private const val ARG_ALLOW_CUSTOM = "allow_custom"

        fun newInstance(
            callKey: String,
            replies: List<String>,
            allowCustomMessage: Boolean
        ): IncomingCallQuickReplyDialogFragment {
            return IncomingCallQuickReplyDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_CALL_KEY, callKey)
                    putStringArrayList(ARG_REPLIES, ArrayList(replies))
                    putBoolean(ARG_ALLOW_CUSTOM, allowCustomMessage)
                }
            }
        }
    }

    var onDismissCallback: (() -> Unit)? = null

    override fun onCancel(dialog: DialogInterface) {
        onDismissCallback?.invoke()
        super.onCancel(dialog)
    }

    override fun onDismiss(dialog: DialogInterface) {
        onDismissCallback?.invoke()
        super.onDismiss(dialog)
    }

    @Suppress("DEPRECATION")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.call_incoming_quick_reply_bottom_sheet, container, false)
        val itemsContainer = root.findViewById<LinearLayout>(R.id.quick_reply_items_container)
        val customTrigger = root.findViewById<AppCompatTextView>(R.id.quick_reply_custom_trigger)
        val customContainer = root.findViewById<LinearLayout>(R.id.quick_reply_custom_container)
        val customInput = root.findViewById<AppCompatEditText>(R.id.quick_reply_custom_input)
        val customSend = root.findViewById<AppCompatTextView>(R.id.quick_reply_custom_send)

        val callViewModel = ViewModelProvider(requireActivity())[CurrentCallViewModel::class.java]
        val targetCallKey = arguments?.getString(ARG_CALL_KEY).orEmpty()
        val replies = arguments?.getStringArrayList(ARG_REPLIES).orEmpty()
        val allowCustomMessage = arguments?.getBoolean(ARG_ALLOW_CUSTOM, false) == true

        // Automatically dismiss if the target incoming call ends, is answered, or is replaced.
        callViewModel.canQuickReplyWithMessage.observe(viewLifecycleOwner) { eligible ->
            if (!eligible) {
                dismissAllowingStateLoss()
            }
        }
        callViewModel.activeIncomingCallKey.observe(viewLifecycleOwner) { activeKey ->
            if (targetCallKey.isEmpty() || activeKey != targetCallKey) {
                dismissAllowingStateLoss()
            }
        }

        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        val minH = (48 * density).toInt()
        val dividerColor = ContextCompat.getColor(ctx, R.color.gray_main2_400)
        val textColor = ContextCompat.getColor(ctx, R.color.in_call_label_color)
        val selectableAttr = TypedValue()
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableAttr, true)

        replies.forEachIndexed { index, reply ->
            if (index > 0) {
                itemsContainer.addView(createDivider(ctx, dividerColor, padH))
            }
            val row = AppCompatTextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                minHeight = minH
                setPadding(padH, padV, padH, padV)
                gravity = Gravity.CENTER_VERTICAL
                text = reply
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(textColor)
                setBackgroundResource(selectableAttr.resourceId)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    callViewModel.declineWithQuickReply(targetCallKey, reply)
                    dismissAllowingStateLoss()
                }
            }
            itemsContainer.addView(row)
        }

        customInput.filters = arrayOf(
            InputFilter.LengthFilter(IncomingCallQuickReplyHelper.MAX_MESSAGE_LENGTH)
        )

        if (allowCustomMessage) {
            if (replies.isNotEmpty()) {
                itemsContainer.addView(createDivider(ctx, dividerColor, padH))
            }
            customTrigger.visibility = View.VISIBLE
            customTrigger.setOnClickListener {
                customTrigger.visibility = View.GONE
                customContainer.visibility = View.VISIBLE
                customInput.post { customInput.showKeyboard() }
            }
            val submitCustom = {
                val sanitized = IncomingCallQuickReplyHelper.sanitizeMessage(customInput.text?.toString())
                if (sanitized != null) {
                    callViewModel.declineWithQuickReply(targetCallKey, sanitized)
                    dismissAllowingStateLoss()
                }
            }
            customSend.setOnClickListener { submitCustom() }
            customInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitCustom()
                    true
                } else {
                    false
                }
            }
        } else {
            customTrigger.visibility = View.GONE
            customContainer.visibility = View.GONE
        }

        return root
    }

    private fun createDivider(ctx: Context, color: Int, marginH: Int): View {
        return View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                marginStart = marginH
                marginEnd = marginH
            }
            setBackgroundColor(color)
            alpha = 0.35f
        }
    }
}
