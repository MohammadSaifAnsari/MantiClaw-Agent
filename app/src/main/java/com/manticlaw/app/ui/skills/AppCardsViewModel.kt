package com.manticlaw.app.ui.skills

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.agent.AppCardLoader
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class AppCardsViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val loader: AppCardLoader,
) : ViewModel() {

    data class AppCardItem(
        val packageName: String,
        val displayName: String,
        val isUserCard: Boolean,
        val sizeBytes: Long,
        val previewText: String,
    )

    private val _cards = MutableStateFlow<List<AppCardItem>>(emptyList())
    val cards: StateFlow<List<AppCardItem>> = _cards.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _isLoading.value = true
            withContext(Dispatchers.IO) {
                val cardMetas = loader.listCards()
                val items = cardMetas.map { meta ->
                    val content = loader.loadCard(meta.packageName) ?: ""
                    AppCardItem(
                        packageName = meta.packageName,
                        displayName = meta.displayName,
                        isUserCard = meta.isCustom,
                        sizeBytes = meta.sizeBytes,
                        previewText = content.take(120)
                    )
                }
                _cards.value = items
            }
            _isLoading.value = false
        }
    }

    fun saveCard(packageName: String, content: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                loader.saveCard(packageName, content)
            }
            _statusMessage.value = "Card saved for $packageName"
            refresh()
        }
    }

    fun deleteUserCard(packageName: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                loader.deleteCard(packageName)
            }
            _statusMessage.value = "User card deleted — bundled card restored if available"
            refresh()
        }
    }

    fun installFromUrl(packageName: String, url: String) {
        viewModelScope.launch {
            _isLoading.value = true
            withContext(Dispatchers.IO) {
                val result = loader.installFromUrl(packageName, url)
                if (result.isSuccess) {
                    _statusMessage.value = "Card installed for $packageName"
                } else {
                    _statusMessage.value = "Install failed: ${result.exceptionOrNull()?.message}"
                }
            }
            _isLoading.value = false
            refresh()
        }
    }

    fun clearStatus() {
        _statusMessage.value = null
    }
}
