package io.heckel.ntfy.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.RadioGroup
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.AfterChangedTextWatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UserFragment : DialogFragment() {
    private var userBaseUrl: String? = null
    private var originalAuthType: String? = null
    private var ready = false
    private var saving = false
    private var validationJob: Job? = null
    private lateinit var baseUrlsInUse: ArrayList<String>
    private lateinit var listener: UserDialogListener
    private lateinit var repository: Repository
    private lateinit var toolbar: MaterialToolbar
    private lateinit var saveMenuItem: MenuItem
    private lateinit var deleteMenuItem: MenuItem
    private lateinit var baseUrlViewLayout: TextInputLayout
    private lateinit var baseUrlView: TextInputEditText
    private lateinit var authTypeView: RadioGroup
    private lateinit var usernameLayout: TextInputLayout
    private lateinit var passwordLayout: TextInputLayout
    private lateinit var tokenLayout: TextInputLayout
    private lateinit var usernameView: TextInputEditText
    private lateinit var passwordView: TextInputEditText
    private lateinit var tokenView: TextInputEditText

    interface UserDialogListener {
        suspend fun onAddUser(dialog: DialogFragment, user: User)
        suspend fun onUpdateUser(dialog: DialogFragment, user: User)
        fun onDeleteUser(dialog: DialogFragment, baseUrl: String)
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = activity as UserDialogListener
        repository = Repository.getInstance(context)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        ready = false
        userBaseUrl = arguments?.getString(BUNDLE_BASE_URL)
        baseUrlsInUse = arguments?.getStringArrayList(BUNDLE_BASE_URLS_IN_USE) ?: arrayListOf()
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_user_dialog, null)
        toolbar = view.findViewById(R.id.user_dialog_toolbar)
        toolbar.setNavigationOnClickListener { dismiss() }
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.user_dialog_action_save -> { saveClicked(); true }
                R.id.user_dialog_action_delete -> {
                    userBaseUrl?.let { listener.onDeleteUser(this, it) }
                    dismiss()
                    true
                }
                else -> false
            }
        }
        saveMenuItem = toolbar.menu.findItem(R.id.user_dialog_action_save)
        deleteMenuItem = toolbar.menu.findItem(R.id.user_dialog_action_delete)
        baseUrlViewLayout = view.findViewById(R.id.user_dialog_base_url_layout)
        baseUrlView = view.findViewById(R.id.user_dialog_base_url)
        authTypeView = view.findViewById(R.id.user_dialog_auth_type)
        usernameLayout = view.findViewById(R.id.user_dialog_username_layout)
        passwordLayout = view.findViewById(R.id.user_dialog_password_layout)
        tokenLayout = view.findViewById(R.id.user_dialog_token_layout)
        usernameView = view.findViewById(R.id.user_dialog_username)
        passwordView = view.findViewById(R.id.user_dialog_password)
        tokenView = view.findViewById(R.id.user_dialog_token)
        view.findViewById<TextView>(R.id.user_dialog_description).setText(R.string.auth_user_description)
        val editing = userBaseUrl != null
        toolbar.setTitle(if (editing) R.string.user_dialog_title_edit else R.string.user_dialog_title_add)
        saveMenuItem.setTitle(if (editing) R.string.common_button_save else R.string.user_dialog_button_add)
        deleteMenuItem.isVisible = editing
        baseUrlViewLayout.visibility = if (editing) View.GONE else View.VISIBLE
        saveMenuItem.isEnabled = false
        val watcher = AfterChangedTextWatcher { validateInput() }
        listOf(baseUrlView, usernameView, passwordView, tokenView).forEach { it.addTextChangedListener(watcher) }
        authTypeView.setOnCheckedChangeListener { _, _ ->
            passwordView.text?.clear()
            tokenView.text?.clear()
            updateAuthFields()
            validateInput()
        }
        setFieldsEnabled(false)
        updateAuthFields()
        lifecycleScope.launch {
            val existing = userBaseUrl?.let { key -> withContext(Dispatchers.IO) { repository.getUser(key) } }
            originalAuthType = existing?.authType
            usernameView.setText(savedInstanceState?.getString("editedUsername") ?: existing?.username.orEmpty())
            val selectedType = savedInstanceState?.getString("editedAuthType") ?: originalAuthType
            authTypeView.check(if (selectedType == "token") R.id.user_dialog_auth_token else R.id.user_dialog_auth_basic)
            ready = true
            setFieldsEnabled(true)
            updateAuthFields()
            validateInput()
        }
        return Dialog(requireContext(), R.style.Theme_App_FullScreenDialog).apply { setContentView(view) }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onResume() {
        super.onResume()
        val focusView = if (userBaseUrl == null) baseUrlView else if (isToken()) tokenView else usernameView
        focusView.postDelayed({
            if (!isAdded) return@postDelayed
            focusView.requestFocus()
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(focusView, InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (ready) {
            outState.putString("editedUsername", usernameView.text.toString())
            outState.putString("editedAuthType", if (isToken()) "token" else "basic")
        }
    }

    private fun setFieldsEnabled(enabled: Boolean) {
        listOf(baseUrlView, usernameView, passwordView, tokenView).forEach { it.isEnabled = enabled }
        for (index in 0 until authTypeView.childCount) authTypeView.getChildAt(index).isEnabled = enabled
        deleteMenuItem.isEnabled = enabled
    }

    private fun isToken() = authTypeView.checkedRadioButtonId == R.id.user_dialog_auth_token

    private fun updateAuthFields() {
        val token = isToken()
        usernameLayout.visibility = if (token) View.GONE else View.VISIBLE
        passwordLayout.visibility = if (token) View.GONE else View.VISIBLE
        tokenLayout.visibility = if (token) View.VISIBLE else View.GONE
        passwordLayout.hint = getString(if (originalAuthType == "basic") R.string.auth_password_keep else R.string.auth_password)
        tokenLayout.hint = getString(if (originalAuthType == "token") R.string.auth_token_keep else R.string.auth_token)
    }

    private suspend fun createUser(baseUrl: String, authType: String, username: String, password: String, token: String): User {
        // Прежний секрет читается только из хранилища и сохраняется только для того же типа.
        val old = if (userBaseUrl != null) repository.getUser(baseUrl) else null
        val result = validateUserForm(baseUrl, authType, username, password, token, old)
        require(result.addressError == null) { result.addressError.orEmpty() }
        require(result.credentialsError == null) { result.credentialsError.orEmpty() }
        return requireNotNull(result.user)
    }

    private fun saveClicked() {
        if (!ready || saving || !saveMenuItem.isEnabled) return
        validationJob?.cancel()
        saving = true
        saveMenuItem.isEnabled = false
        setFieldsEnabled(false)
        val baseUrl = userBaseUrl ?: baseUrlView.text.toString()
        val authType = if (isToken()) "token" else "basic"
        val username = usernameView.text.toString()
        val password = passwordView.text.toString()
        val token = tokenView.text.toString()
        val owner = requireActivity()
        val adding = userBaseUrl == null
        owner.lifecycleScope.launch {
            try {
                // Запись и refresh завершаются даже при закрытии формы или смене Activity.
                withContext(NonCancellable + Dispatchers.IO) {
                    val result = createUser(baseUrl, authType, username, password, token)
                    if (adding) listener.onAddUser(this@UserFragment, result)
                    else listener.onUpdateUser(this@UserFragment, result)
                }
                if (isAdded) dismissAllowingStateLoss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isAdded) return@launch
                saving = false
                setFieldsEnabled(true)
                (if (isToken()) tokenLayout else passwordLayout).error = getString(R.string.auth_invalid_credentials)
                saveMenuItem.isEnabled = true
            }
        }
    }

    private fun validateInput() {
        if (!ready || saving) return
        validationJob?.cancel()
        saveMenuItem.isEnabled = false
        val baseUrl = userBaseUrl ?: baseUrlView.text.toString()
        val authType = if (isToken()) "token" else "basic"
        val username = usernameView.text.toString()
        val password = passwordView.text.toString()
        val token = tokenView.text.toString()
        baseUrlViewLayout.error = null
        passwordLayout.error = null
        tokenLayout.error = null
        validationJob = lifecycleScope.launch {
            try {
                val old = if (userBaseUrl != null) withContext(Dispatchers.IO) { repository.getUser(baseUrl) } else null
                val result = validateUserForm(baseUrl, authType, username, password, token, old)
                baseUrlViewLayout.error = result.addressError
                if (result.credentialsError != null && (if (isToken()) token else password).isNotEmpty()) {
                    (if (isToken()) tokenLayout else passwordLayout).error = result.credentialsError
                }
                val candidate = result.user ?: return@launch
                val (conflict, duplicate) = withContext(Dispatchers.IO) {
                    val canonical = repository.getCanonicalBaseUrl(candidate.baseUrl)
                    val endpoints = if (repository.getServerProfiles().any { it.canonicalBaseUrl == canonical }) {
                        repository.getServerEndpoints(canonical)
                    } else listOf(canonical)
                    val conflict = endpoints.any { endpoint ->
                        repository.getCustomHeaders(endpoint).any { it.name.equals("Authorization", ignoreCase = true) }
                    }
                    val duplicate = userBaseUrl == null && (baseUrlsInUse.contains(canonical) || repository.getUser(canonical) != null)
                    conflict to duplicate
                }
                if (conflict) baseUrlViewLayout.error = getString(R.string.user_dialog_base_url_error_authorization_header_exists)
                if (duplicate) baseUrlViewLayout.error = "Для этого сервера уже сохранены учётные данные"
                saveMenuItem.isEnabled = !conflict && !duplicate
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                baseUrlViewLayout.error = "Не удалось проверить настройки сервера"
                saveMenuItem.isEnabled = false
            }
        }
    }

    companion object {
        const val TAG = "NtfyUserFragment"
        private const val BUNDLE_BASE_URL = "baseUrl"
        private const val BUNDLE_BASE_URLS_IN_USE = "baseUrlsInUse"

        fun newInstance(user: User?, baseUrlsInUse: ArrayList<String>): UserFragment = UserFragment().apply {
            arguments = Bundle().apply {
                putStringArrayList(BUNDLE_BASE_URLS_IN_USE, baseUrlsInUse)
                user?.let { putString(BUNDLE_BASE_URL, it.baseUrl) }
            }
        }
    }
}
