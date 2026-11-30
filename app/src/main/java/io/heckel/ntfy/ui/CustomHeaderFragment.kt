package io.heckel.ntfy.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.R
import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.util.AfterChangedTextWatcher
import io.heckel.ntfy.util.validUrl
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CustomHeaderFragment : DialogFragment() {
    private var header: CustomHeader? = null
    private var ready = false
    private var saving = false
    private var validationJob: Job? = null
    private lateinit var listener: CustomHeaderDialogListener
    private lateinit var repository: Repository

    private lateinit var toolbar: MaterialToolbar
    private lateinit var saveMenuItem: MenuItem
    private lateinit var deleteMenuItem: MenuItem
    private lateinit var descriptionView: TextView
    private lateinit var baseUrlViewLayout: TextInputLayout
    private lateinit var baseUrlView: TextInputEditText
    private lateinit var headerNameView: TextInputEditText
    private lateinit var headerValueView: TextInputEditText
    private lateinit var headerNameLayout: TextInputLayout

    interface CustomHeaderDialogListener {
        suspend fun onAddCustomHeader(dialog: DialogFragment, header: CustomHeader)
        suspend fun onUpdateCustomHeader(dialog: DialogFragment, oldHeader: CustomHeader, newHeader: CustomHeader)
        suspend fun onDeleteCustomHeader(dialog: DialogFragment, header: CustomHeader)
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = activity as CustomHeaderDialogListener
        repository = Repository.getInstance(context)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (activity == null) {
            throw IllegalStateException("Activity cannot be null")
        }

        ready = false
        val baseUrl = arguments?.getString(BUNDLE_BASE_URL)
        val headerName = arguments?.getString(BUNDLE_HEADER_NAME)
        val editing = baseUrl != null && headerName != null

        // Build root view
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_custom_header_dialog, null)

        // Setup toolbar
        toolbar = view.findViewById(R.id.custom_header_dialog_toolbar)
        toolbar.setNavigationOnClickListener {
            dismiss()
        }
        toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.custom_header_dialog_action_save -> {
                    saveClicked()
                    true
                }
                R.id.custom_header_dialog_action_delete -> {
                    saveClicked(delete = true)
                    true
                }
                else -> false
            }
        }
        saveMenuItem = toolbar.menu.findItem(R.id.custom_header_dialog_action_save)
        deleteMenuItem = toolbar.menu.findItem(R.id.custom_header_dialog_action_delete)

        // Setup views
        descriptionView = view.findViewById(R.id.custom_header_dialog_description)
        baseUrlViewLayout = view.findViewById(R.id.custom_header_dialog_base_url_layout)
        baseUrlView = view.findViewById(R.id.custom_header_dialog_base_url)
        headerNameView = view.findViewById(R.id.custom_header_dialog_name)
        headerValueView = view.findViewById(R.id.custom_header_dialog_value)
        headerNameLayout = view.findViewById(R.id.custom_header_dialog_name_layout)

        if (!editing) {
            toolbar.setTitle(R.string.custom_headers_dialog_title_add)
            descriptionView.text = getString(R.string.custom_headers_dialog_description_add)
            baseUrlViewLayout.visibility = View.VISIBLE
            saveMenuItem.setTitle(R.string.common_button_add)
            deleteMenuItem.isVisible = false
        } else {
            toolbar.setTitle(R.string.custom_headers_dialog_title_edit)
            descriptionView.text = getString(R.string.custom_headers_dialog_description_edit)
            baseUrlViewLayout.visibility = View.GONE
            baseUrlView.setText(baseUrl)
            headerNameView.setText(headerName)
            saveMenuItem.setTitle(R.string.common_button_save)
            deleteMenuItem.isVisible = true
        }

        // Validate input when typing
        val textWatcher = AfterChangedTextWatcher {
            validateInput()
        }
        baseUrlView.addTextChangedListener(textWatcher)
        headerNameView.addTextChangedListener(textWatcher)
        headerValueView.addTextChangedListener(textWatcher)

        // Build dialog
        val dialog = Dialog(requireContext(), R.style.Theme_App_FullScreenDialog)
        dialog.setContentView(view)

        setFieldsEnabled(false)
        lifecycleScope.launch {
            if (editing) {
                header = withContext(Dispatchers.IO) {
                    repository.getCustomHeaders(baseUrl!!).firstOrNull { it.name == headerName }
                }
                if (header == null) {
                    headerNameLayout.error = getString(R.string.auth_invalid_credentials)
                    return@launch
                }
                headerValueView.setText(header!!.value)
            }
            ready = true
            setFieldsEnabled(true)
            validateInput()
        }

        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // Show keyboard after the dialog is fully visible
        val focusView = if (header != null) headerNameView else baseUrlView
        focusView.postDelayed({
            if (!isAdded) return@postDelayed
            focusView.requestFocus()
            if (header != null && headerNameView.text != null) {
                headerNameView.setSelection(headerNameView.text!!.length)
            }
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(focusView, InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    private fun setFieldsEnabled(enabled: Boolean) {
        listOf(baseUrlView, headerNameView, headerValueView).forEach { it.isEnabled = enabled }
        saveMenuItem.isEnabled = false
        deleteMenuItem.isEnabled = enabled
    }

    private fun saveClicked(delete: Boolean = false) {
        if (!ready || saving || (!delete && !saveMenuItem.isEnabled)) return
        val old = header
        val newHeader = CustomHeader(
            old?.baseUrl ?: baseUrlView.text.toString(),
            headerNameView.text.toString().trim(),
            headerValueView.text.toString()
        )
        saving = true
        validationJob?.cancel()
        setFieldsEnabled(false)
        val owner = requireActivity()
        owner.lifecycleScope.launch {
            try {
                // Завершаем запись до закрытия формы; секрет не попадает в сообщения ошибок.
                withContext(NonCancellable + Dispatchers.IO) {
                    if (delete && old != null) listener.onDeleteCustomHeader(this@CustomHeaderFragment, old)
                    else if (old == null) listener.onAddCustomHeader(this@CustomHeaderFragment, newHeader)
                    else listener.onUpdateCustomHeader(this@CustomHeaderFragment, old, newHeader)
                }
                if (isAdded) dismissAllowingStateLoss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isAdded) return@launch
                saving = false
                setFieldsEnabled(true)
                headerNameLayout.error = getString(if (e is IllegalArgumentException) {
                    R.string.custom_headers_dialog_error_user_exists
                } else R.string.auth_connection_failed)
                saveMenuItem.isEnabled = true
            }
        }
    }

    private fun validateInput() {
        if (!ready || saving) return

        val baseUrl = baseUrlView.text?.toString() ?: ""
        val headerName = headerNameView.text?.toString()?.trim() ?: ""

        // Clear previous errors
        headerNameLayout.error = null

        // Validate header name and check if a user already exists for this server
        validationJob?.cancel()
        saveMenuItem.isEnabled = false
        if (!validUrl(header?.baseUrl ?: baseUrl)) return
        validationJob = lifecycleScope.launch {
            try {
                var isValid = true
                val targetBaseUrl = if (header != null) header!!.baseUrl else baseUrl

                if (headerName.isNotEmpty()) {
                    if (!validateHeaderName(headerName)) {
                        headerNameLayout.error = getString(R.string.custom_headers_dialog_error_invalid_name)
                        isValid = false
                    } else if (isReservedHeader(headerName)) {
                        headerNameLayout.error = getString(R.string.custom_headers_dialog_error_reserved_name)
                        isValid = false
                    } else if (isDuplicateHeader(targetBaseUrl, headerName)) {
                        headerNameLayout.error = getString(R.string.custom_headers_dialog_error_duplicate)
                        isValid = false
                    } else if (headerName.equals("Authorization", ignoreCase = true) && hasUserForServer(targetBaseUrl)) {
                        headerNameLayout.error = getString(R.string.custom_headers_dialog_error_user_exists)
                        isValid = false
                    }
                }
                if (header == null) {
                    // Для нового заголовка обязательны адрес и имя.
                    saveMenuItem.isEnabled = validUrl(baseUrl)
                            && headerName.isNotEmpty()
                            && isValid
                } else {
                    // Пустое значение заголовка допустимо.
                    saveMenuItem.isEnabled = headerName.isNotEmpty()
                            && isValid
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveMenuItem.isEnabled = false
            }
        }
    }

    private fun validateHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false

        // HTTP header names should only contain ASCII letters, digits, and hyphens
        // and must not start or end with hyphens
        val regex = Regex("^[A-Za-z0-9][A-Za-z0-9\\-]*[A-Za-z0-9]$|^[A-Za-z0-9]$")
        return regex.matches(name)
    }

    private fun isReservedHeader(name: String): Boolean {
        // These headers are already set by ntfy and cannot be overridden
        val nameLower = name.lowercase()
        val reservedHeaders = setOf(
            "user-agent",
            "host",
            "connection",
            "upgrade",
            "accept-encoding"
        )
        // Also block all WebSocket-related headers
        return reservedHeaders.contains(nameLower) || nameLower.startsWith("sec-websocket-")
    }

    private suspend fun isDuplicateHeader(baseUrl: String, headerName: String): Boolean {
        if (!this::repository.isInitialized || !validUrl(baseUrl)) {
            return false
        }
        val existingHeaders = withContext(Dispatchers.IO) {
            repository.getCustomHeaders(baseUrl)
        }
        return existingHeaders.any { existingHeader ->
            // When editing, exclude the current header being edited
            val isCurrentHeader = header != null && 
                existingHeader.baseUrl == header!!.baseUrl && 
                existingHeader.name == header!!.name
            !isCurrentHeader && existingHeader.name.equals(headerName, ignoreCase = true)
        }
    }

    private suspend fun hasUserForServer(baseUrl: String): Boolean {
        if (!this::repository.isInitialized || !validUrl(baseUrl)) {
            return false
        }
        return withContext(Dispatchers.IO) {
            repository.getUser(baseUrl) != null
        }
    }

    companion object {
        const val TAG = "NtfyCustomHeaderFragment"
        private const val BUNDLE_BASE_URL = "baseUrl"
        private const val BUNDLE_HEADER_NAME = "headerName"

        fun newInstance(header: CustomHeader?): CustomHeaderFragment {
            val fragment = CustomHeaderFragment()
            val args = Bundle()
            if (header != null) {
                args.putString(BUNDLE_BASE_URL, header.baseUrl)
                args.putString(BUNDLE_HEADER_NAME, header.name)
            }
            fragment.arguments = args
            return fragment
        }
    }
}
