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
package org.linphone.ui.main.voicemail.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.UiThread
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.linphone.R
import org.linphone.core.tools.Log
import org.linphone.databinding.VoicemailListFragmentBinding
import org.linphone.ui.main.fragment.GenericMainFragment
import org.linphone.ui.main.voicemail.adapter.VoicemailListAdapter
import org.linphone.ui.main.voicemail.model.VoicemailModel
import org.linphone.ui.main.voicemail.viewmodel.VoicemailListViewModel

@UiThread
class VoicemailListFragment : GenericMainFragment() {
    companion object {
        private const val TAG = "[Voicemail List Fragment]"
    }

    private lateinit var binding: VoicemailListFragmentBinding

    private lateinit var listViewModel: VoicemailListViewModel

    private val adapter = VoicemailListAdapter()

    private var resumedOnce = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = VoicemailListFragmentBinding.inflate(layoutInflater)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listViewModel = ViewModelProvider(this)[VoicemailListViewModel::class.java]

        binding.lifecycleOwner = viewLifecycleOwner
        binding.viewModel = listViewModel
        observeToastEvents(listViewModel)

        binding.setBackClickListener {
            goBack()
        }

        binding.voicemailList.layoutManager = LinearLayoutManager(requireContext())
        binding.voicemailList.adapter = adapter

        binding.swipeRefresh.setOnRefreshListener {
            listViewModel.refresh()
        }

        listViewModel.voicemails.observe(viewLifecycleOwner) {
            Log.i("$TAG Voicemail list ready with [${it.size}] items")
            adapter.submitList(it)
        }

        listViewModel.fetchInProgress.observe(viewLifecycleOwner) {
            binding.swipeRefresh.isRefreshing = it
        }

        adapter.playClickedEvent.observe(viewLifecycleOwner) {
            it.consume { model ->
                listViewModel.togglePlay(model)
            }
        }

        adapter.menuClickedEvent.observe(viewLifecycleOwner) {
            it.consume { (anchor, model) ->
                showMenu(anchor, model)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // the list may have changed on a desk phone or the web portal while we were away
        if (resumedOnce) listViewModel.refresh()
        resumedOnce = true
    }

    override fun onPause() {
        listViewModel.stopPlayback()
        super.onPause()
    }

    private fun showMenu(anchor: View, model: VoicemailModel) {
        val popup = PopupMenu(requireContext(), anchor)
        val read = model.isRead.value == true
        if (model.message.callerNumber.isNotBlank()) {
            popup.menu.add(0, 1, 0, R.string.voicemail_call_back)
        }
        popup.menu.add(0, 2, 1, if (read) R.string.voicemail_mark_unread else R.string.voicemail_mark_read)
        popup.menu.add(0, 3, 2, R.string.voicemail_delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> listViewModel.callBack(model)
                2 -> listViewModel.setRead(model, !read)
                3 -> confirmDelete(model)
            }
            true
        }
        popup.show()
    }

    private fun confirmDelete(model: VoicemailModel) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.voicemail_delete_confirm_title)
            .setMessage(model.displayName)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.voicemail_delete) { _, _ ->
                listViewModel.delete(model)
            }
            .show()
    }
}
