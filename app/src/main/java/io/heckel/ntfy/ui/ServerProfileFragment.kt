package io.heckel.ntfy.ui

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.ServerProfile
import io.heckel.ntfy.service.SubscriberServiceManager
import io.heckel.ntfy.util.AfterChangedTextWatcher
import io.heckel.ntfy.util.parseEndpointList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServerProfileFragment : DialogFragment() {
    interface Listener {
        fun onServerProfileSaved()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_server_profile_dialog, null)
        val key = view.findViewById<TextView>(R.id.server_profile_key)
        val name = view.findViewById<TextInputEditText>(R.id.server_profile_name)
        val endpoints = view.findViewById<TextInputEditText>(R.id.server_profile_endpoints)
        val publicUrl = view.findViewById<TextInputEditText>(R.id.server_profile_public_url)
        val endpointsLayout = view.findViewById<TextInputLayout>(R.id.server_profile_endpoints_layout)
        val publicLayout = view.findViewById<TextInputLayout>(R.id.server_profile_public_url_layout)
        val error = view.findViewById<TextView>(R.id.server_profile_error)
        val httpWarning = view.findViewById<TextView>(R.id.server_profile_http_warning)
        val owner = requireActivity()
        val appContext = requireContext().applicationContext
        val repository = Repository.getInstance(appContext)
        var profile: ServerProfile? = null
        var ready = false
        var saving = false
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.server_profile_title)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.common_button_save, null)
            .create()
        fun validate(): Boolean {
            if (!ready || saving) return false
            endpointsLayout.error = null
            publicLayout.error = null
            val parsed = try { parseEndpointList(endpoints.text.toString()) } catch (e: IllegalArgumentException) {
                endpointsLayout.error = e.message
                null
            }
            val parsedPublic = try {
                parseEndpointList(publicUrl.text.toString()).also { require(it.size == 1) }
            } catch (_: IllegalArgumentException) {
                publicLayout.error = getString(R.string.server_public_invalid)
                null
            }
            httpWarning.visibility = if (parsed?.any { it.startsWith("http://") } == true || parsedPublic?.any { it.startsWith("http://") } == true) View.VISIBLE else View.GONE
            return parsed != null && parsedPublic != null
        }
        dialog.setOnShowListener {
            val save = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            save.isEnabled = false
            val watcher = AfterChangedTextWatcher { save.isEnabled = validate() }
            endpoints.addTextChangedListener(watcher)
            publicUrl.addTextChangedListener(watcher)
            lifecycleScope.launch {
                val url = arguments?.getString(BUNDLE_KEY)
                if (url != null) {
                    val loaded = withContext(Dispatchers.IO) { repository.getServerProfile(url) }
                    val addresses = withContext(Dispatchers.IO) { repository.getServerEndpoints(loaded.canonicalBaseUrl) }
                    profile = loaded
                    key.text = getString(R.string.server_profile_key, loaded.canonicalBaseUrl)
                    name.setText(loaded.displayName.orEmpty())
                    endpoints.setText(addresses.joinToString(";"))
                    publicUrl.setText(loaded.publicBaseUrl)
                } else {
                    key.setText(R.string.server_profile_new_key)
                }
                ready = true
                save.isEnabled = validate()
            }
            save.setOnClickListener {
                if (!validate()) return@setOnClickListener
                val addresses = parseEndpointList(endpoints.text.toString())
                val publicAddress = parseEndpointList(publicUrl.text.toString()).single()
                val updated = ServerProfile(
                    canonicalBaseUrl = profile?.canonicalBaseUrl ?: publicAddress,
                    displayName = name.text.toString().trim().ifEmpty { null },
                    publicBaseUrl = publicAddress,
                    configRevision = profile?.configRevision ?: 0
                )
                saving = true
                save.isEnabled = false
                error.visibility = View.GONE
                owner.lifecycleScope.launch {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) {
                            if (profile == null) {
                                require(repository.getServerProfiles().none { it.canonicalBaseUrl == updated.canonicalBaseUrl } &&
                                    repository.getCanonicalBaseUrl(updated.canonicalBaseUrl) == updated.canonicalBaseUrl) {
                                    appContext.getString(R.string.server_profile_exists)
                                }
                            }
                            repository.saveServerProfile(updated, addresses)
                            SubscriberServiceManager(appContext).refresh()
                        }
                        if (isAdded) {
                            (activity as? Listener)?.onServerProfileSaved()
                            dismissAllowingStateLoss()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalArgumentException) {
                        if (!isAdded) return@launch
                        error.text = e.message ?: getString(R.string.server_profile_save_error)
                        error.visibility = View.VISIBLE
                        saving = false
                        save.isEnabled = validate()
                    } catch (_: Exception) {
                        if (!isAdded) return@launch
                        error.setText(R.string.server_profile_save_error)
                        error.visibility = View.VISIBLE
                        saving = false
                        save.isEnabled = validate()
                    }
                }
            }
        }
        return dialog
    }

    companion object {
        const val TAG = "NtfyServerProfileFragment"
        private const val BUNDLE_KEY = "canonicalBaseUrl"
        fun newInstance(baseUrl: String?) = ServerProfileFragment().apply {
            arguments = Bundle().apply { putString(BUNDLE_KEY, baseUrl) }
        }
    }
}
