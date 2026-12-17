/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.settings

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import org.schabi.newpipe.R
import org.schabi.newpipe.sync.ProfileStatus
import org.schabi.newpipe.sync.ProfileSync

/** Sign-in to the online profile and its state. */
class ProfileSettingsFragment : BasePreferenceFragment() {
    private val sync by lazy { ProfileSync.getInstance(requireContext()) }
    private val account by lazy { requirePreference<Preference>(R.string.profile_account_key) }
    private val syncNow by lazy { requirePreference<Preference>(R.string.profile_sync_now_key) }
    private val signOut by lazy { requirePreference<Preference>(R.string.profile_sign_out_key) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResourceRegistry()

        account.setOnPreferenceClickListener {
            if (sync.status.value == ProfileStatus.SignedOut) {
                ProfileSignInDialog().show(childFragmentManager, null)
            }
            true
        }
        syncNow.setOnPreferenceClickListener {
            lifecycleScope.launch { sync.syncNow() }
            true
        }
        signOut.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.profile_sign_out)
                .setMessage(R.string.profile_sign_out_message)
                .setPositiveButton(R.string.profile_sign_out) { _, _ ->
                    lifecycleScope.launch { sync.signOut() }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            true
        }
    }

    override fun onViewCreated(rootView: View, savedInstanceState: Bundle?) {
        super.onViewCreated(rootView, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                sync.status.collect(::show)
            }
        }
    }

    private fun show(status: ProfileStatus?) {
        val signedIn = status as? ProfileStatus.SignedIn
        syncNow.isVisible = signedIn != null
        signOut.isVisible = signedIn != null
        if (signedIn == null) {
            account.setTitle(R.string.profile_sign_in)
            account.setSummary(R.string.profile_sign_in_summary)
            return
        }
        account.title = signedIn.username
        account.summary = signedIn.serverUrl
        syncNow.isEnabled = !signedIn.running
        syncNow.summary = when {
            signedIn.running -> getString(R.string.profile_syncing)

            signedIn.error != null -> getString(R.string.profile_sync_failed, signedIn.error)

            signedIn.lastSync == 0L -> null

            else -> getString(
                R.string.profile_last_sync,
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(signedIn.lastSync))
            )
        }
    }
}
