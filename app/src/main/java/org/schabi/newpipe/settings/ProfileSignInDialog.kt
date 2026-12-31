/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.settings

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import net.newpipe.sync.SyncException
import net.newpipe.sync.UnknownCertificateException
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.DialogProfileSignInBinding
import org.schabi.newpipe.sync.ProfileSync

/** Asks for server, user name and password, and stays open until the sign-in has succeeded. */
class ProfileSignInDialog : DialogFragment() {
    private var binding: DialogProfileSignInBinding? = null

    /** What was typed as server, and the address with the certificate the user was asked about. */
    private var askedAbout: Pair<String, String>? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val binding = DialogProfileSignInBinding.inflate(layoutInflater).also { binding = it }
        return AlertDialog.Builder(requireContext())
            .setTitle(R.string.profile_sign_in)
            .setView(binding.root)
            .setPositiveButton(R.string.profile_sign_in, null)
            .setNeutralButton(R.string.profile_create_account, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        // Listeners passed to the builder would close the dialog
        button(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submit(register = false) }
        button(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { submit(register = true) }
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private fun button(which: Int) = (requireDialog() as AlertDialog).getButton(which)

    private fun submit(register: Boolean) {
        val binding = binding ?: return
        val server = binding.profileServer.text.toString()
        val username = binding.profileUsername.text.toString()
        val password = binding.profilePassword.text.toString()
        if (server.isBlank() || username.isBlank() || password.isEmpty()) {
            showError(getString(R.string.profile_fill_in_everything))
            return
        }

        // Pressing the button again after the question confirms the server
        val confirmed = askedAbout?.takeIf { it.first == server }?.second
        setBusy(true)
        lifecycleScope.launch {
            try {
                ProfileSync.getInstance(requireContext())
                    .signIn(confirmed ?: server, username, password, register)
                dismissAllowingStateLoss()
            } catch (e: UnknownCertificateException) {
                askedAbout = server to e.pinnedUrl
                setBusy(false)
                showError(getString(R.string.profile_check_code, e.checkCode))
            } catch (e: SyncException) {
                setBusy(false)
                showError(e.message.orEmpty())
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding?.profileProgress?.isVisible = busy
        binding?.profileError?.isVisible = false
        button(DialogInterface.BUTTON_POSITIVE).isEnabled = !busy
        button(DialogInterface.BUTTON_NEUTRAL).isEnabled = !busy
    }

    private fun showError(message: String) {
        binding?.profileError?.isVisible = true
        binding?.profileError?.text = message
    }
}
