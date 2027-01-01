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
package org.linphone.ui.main.settings.fragment

import android.graphics.Rect
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioGroup
import androidx.annotation.UiThread
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.radiobutton.MaterialRadioButton
import org.linphone.R
import org.linphone.databinding.SettingsRingPriorityFragmentBinding
import org.linphone.ui.main.fragment.GenericMainFragment
import org.linphone.ui.main.settings.ringpriority.RingPriority
import org.linphone.ui.main.settings.viewmodel.RingPriorityViewModel

/** Settings > Calls > "Ring first on": one radio list of the user's devices, the delay for the others, one line. */
@UiThread
class SettingsRingPriorityFragment : GenericMainFragment() {
    private lateinit var binding: SettingsRingPriorityFragmentBinding

    private lateinit var viewModel: RingPriorityViewModel

    // radio values by view id, and the rows the list was built from (rebuilt only when they change)
    private val ringFirstValues = HashMap<Int, String>()
    private val delayValues = HashMap<Int, Any>()
    private var builtRows: List<RingPriority.Row>? = null
    private val moreRows = ArrayList<View>()
    private var moreHeader: AppCompatTextView? = null
    private var updating = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = SettingsRingPriorityFragmentBinding.inflate(layoutInflater)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewModel = ViewModelProvider(this)[RingPriorityViewModel::class.java]
        binding.lifecycleOwner = viewLifecycleOwner
        binding.viewModel = viewModel
        binding.setBackClickListener {
            goBack()
        }

        buildDelays()

        binding.ringFirstGroup.setOnCheckedChangeListener { _: RadioGroup, id: Int ->
            if (updating || id == View.NO_ID) return@setOnCheckedChangeListener
            ringFirstValues[id]?.let { viewModel.pickRingFirst(it) }
        }
        binding.delayGroup.setOnCheckedChangeListener { _: RadioGroup, id: Int ->
            if (updating || id == View.NO_ID) return@setOnCheckedChangeListener
            delayValues[id]?.let { viewModel.pickOthersAfter(it) }
        }

        viewModel.configured.observe(viewLifecycleOwner) { configured ->
            // provisioning took the URL away while the page was open
            if (configured == false) goBack()
        }
        viewModel.ui.observe(viewLifecycleOwner) { ui -> render(ui) }
        viewModel.moreExpanded.observe(viewLifecycleOwner) { showMore() }
        viewModel.saving.observe(viewLifecycleOwner) { saving ->
            setEnabled(saving != true)
            revealSaveError()
        }
        viewModel.saveError.observe(viewLifecycleOwner) { revealSaveError() }
    }

    // the error line sits under the choices: scroll it into view so a tap near the top still sees why it went back
    private fun revealSaveError() {
        if (viewModel.saveError.value == null || viewModel.saving.value == true) return
        binding.saveError.post {
            val error = binding.saveError
            if (error.visibility != View.VISIBLE) return@post
            error.requestRectangleOnScreen(Rect(0, 0, error.width, error.height))
            error.announceForAccessibility(error.text)
        }
    }

    private fun radio(text: CharSequence): MaterialRadioButton {
        val button = MaterialRadioButton(requireContext())
        button.id = View.generateViewId()
        button.text = text
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        button.setTextColor(themeColor(R.attr.color_main2_900))
        button.isUseMaterialThemeColors = false
        button.buttonTintList = android.content.res.ColorStateList.valueOf(themeColor(R.attr.color_main1_500))
        val pad = (8 * resources.displayMetrics.density).toInt()
        button.setPadding(button.paddingLeft, pad, button.paddingRight, pad)
        button.layoutParams = RadioGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return button
    }

    private fun themeColor(attr: Int): Int {
        val value = TypedValue()
        requireContext().theme.resolveAttribute(attr, value, true)
        return if (value.resourceId != 0) ContextCompat.getColor(requireContext(), value.resourceId) else value.data
    }

    private fun buildDelays() {
        val labels = mapOf<Any, String>(
            5 to getString(R.string.settings_calls_ring_first_after_5),
            10 to getString(R.string.settings_calls_ring_first_after_10),
            15 to getString(R.string.settings_calls_ring_first_after_15),
            20 to getString(R.string.settings_calls_ring_first_after_20),
            RingPriority.NEVER to getString(R.string.settings_calls_ring_first_after_never)
        )
        for (value in RingPriority.DELAYS) {
            val button = radio(labels.getValue(value))
            delayValues[button.id] = value
            binding.delayGroup.addView(button)
        }
    }

    private fun label(row: RingPriority.Row): CharSequence {
        if (row.secondary.isEmpty()) return row.label
        val text = SpannableStringBuilder(row.label).append("\n")
        val start = text.length
        text.append(row.secondary)
        text.setSpan(RelativeSizeSpan(0.8f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    private fun buildRows(rows: List<RingPriority.Row>) {
        val group = binding.ringFirstGroup
        group.removeAllViews()
        ringFirstValues.clear()
        moreRows.clear()
        moreHeader = null
        for (row in rows.filter { !it.more }) {
            val button = radio(label(row))
            ringFirstValues[button.id] = row.value
            group.addView(button)
        }
        val more = rows.filter { it.more }
        if (more.isNotEmpty()) {
            val header = AppCompatTextView(requireContext())
            header.text = getString(R.string.settings_calls_ring_first_more)
            header.setTextAppearance(R.style.settings_title_style)
            header.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.caret_down, 0)
            header.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
                themeColor(R.attr.color_main2_600)
            )
            val pad = (12 * resources.displayMetrics.density).toInt()
            header.setPadding(0, pad, 0, pad)
            header.isClickable = true
            header.setOnClickListener { viewModel.toggleMore() }
            header.layoutParams = RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            group.addView(header)
            moreHeader = header
            for (row in more) {
                val button = radio(label(row))
                ringFirstValues[button.id] = row.value
                group.addView(button)
                moreRows.add(button)
            }
        }
        builtRows = rows
        showMore()
    }

    private fun showMore() {
        val open = viewModel.moreExpanded.value == true
        for (v in moreRows) v.visibility = if (open) View.VISIBLE else View.GONE
        moreHeader?.setCompoundDrawablesRelativeWithIntrinsicBounds(
            0,
            0,
            if (open) R.drawable.caret_up else R.drawable.caret_down,
            0
        )
    }

    private fun render(ui: RingPriorityViewModel.Ui) {
        updating = true
        try {
            if (ui.rows != builtRows) buildRows(ui.rows)
            val checkedRow = ringFirstValues.entries.firstOrNull { it.value.equals(ui.ringFirst, ignoreCase = true) }?.key
            if (checkedRow != null && binding.ringFirstGroup.checkedRadioButtonId != checkedRow) {
                binding.ringFirstGroup.check(checkedRow)
            }
            if (ui.rows.any { it.more && it.value == ui.ringFirst } && viewModel.moreExpanded.value != true) {
                viewModel.toggleMore()
            }
            val checkedDelay = delayValues.entries.firstOrNull { it.value == ui.othersAfter }?.key
            if (checkedDelay != null && binding.delayGroup.checkedRadioButtonId != checkedDelay) {
                binding.delayGroup.check(checkedDelay)
            }
            setEnabled(viewModel.saving.value != true)
        } finally {
            updating = false
        }
    }

    private fun setEnabled(enabled: Boolean) {
        val delayOn = enabled && viewModel.ui.value?.delayEnabled == true
        for (i in 0 until binding.ringFirstGroup.childCount) {
            binding.ringFirstGroup.getChildAt(i).isEnabled = enabled
        }
        for (i in 0 until binding.delayGroup.childCount) {
            binding.delayGroup.getChildAt(i).isEnabled = delayOn
        }
        binding.delayTitle.alpha = if (viewModel.ui.value?.delayEnabled == true) 1f else 0.5f
    }
}
