package io.heckel.ntfy.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DefaultServerFragment : DialogFragment() {
    private lateinit var listener: DefaultServerDialogListener

    interface DefaultServerDialogListener {
        fun onDefaultServerUpdated(dialog: DialogFragment, url: String)
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = activity as DefaultServerDialogListener
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_default_server_selection, null)
        val spinner = view.findViewById<Spinner>(R.id.server_default_selection)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.server_default_title)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.common_button_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
            lifecycleScope.launch {
                val repository = Repository.getInstance(requireContext())
                val profiles = withContext(Dispatchers.IO) {
                    repository.ensureServerProfile(getString(R.string.app_base_url))
                    arguments?.getString(BUNDLE_CURRENT_URL)?.takeIf { it.isNotEmpty() }?.let { repository.ensureServerProfile(it) }
                    repository.getServerProfiles()
                }
                val labels = listOf(getString(R.string.server_default_builtin)) + profiles.map {
                    it.displayName?.takeIf { name -> name.isNotBlank() }?.let { name -> "$name — ${it.canonicalBaseUrl}" } ?: it.canonicalBaseUrl
                }
                spinner.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, labels)
                val current = arguments?.getString(BUNDLE_CURRENT_URL)
                val canonical = current?.takeIf { it.isNotEmpty() }?.let { withContext(Dispatchers.IO) { repository.getCanonicalBaseUrl(it) } }
                spinner.setSelection(profiles.indexOfFirst { it.canonicalBaseUrl == canonical } + 1)
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).apply {
                    isEnabled = true
                    setOnClickListener {
                        val position = spinner.selectedItemPosition
                        listener.onDefaultServerUpdated(this@DefaultServerFragment, if (position == 0) "" else profiles[position - 1].canonicalBaseUrl)
                        dismiss()
                    }
                }
            }
        }
        return dialog
    }

    companion object {
        const val TAG = "NtfyDefaultServerFragment"
        private const val BUNDLE_CURRENT_URL = "currentUrl"
        fun newInstance(currentUrl: String?) = DefaultServerFragment().apply {
            arguments = Bundle().apply { putString(BUNDLE_CURRENT_URL, currentUrl) }
        }
    }
}
