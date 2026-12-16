package dev.rxzone.one.vm

import android.app.Application
import android.text.TextUtils
import androidx.lifecycle.viewModelScope
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.SubscriptionItem
import dev.rxzone.one.enums.EConfigType
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.handler.SettingsChangeManager
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.handler.SubscriptionUpdater
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SubscriptionEditError { Url, Interval }

internal fun SubscriptionItem.invalidSettings(): SubscriptionEditError? = when {
    url.isNotEmpty() && (!Utils.isValidUrl(url) || (!allowInsecureUrl && !Utils.isValidSubUrl(url))) -> SubscriptionEditError.Url
    autoUpdate && updateInterval < AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES -> SubscriptionEditError.Interval
    else -> null
}

internal fun SubscriptionItem.withSubscriptionMetadata(current: SubscriptionItem): SubscriptionItem =
    copy(addedTime = current.addedTime, lastUpdated = current.lastUpdated, usageInfo = current.usageInfo)

class SubEditViewModel(application: Application) : BaseViewModel(application) {

    sealed interface SubEditViewModelEvent : ViewModelEvent {
        object SaveSuccess : SubEditViewModelEvent
        object DeleteSuccess : SubEditViewModelEvent
    }

    fun getProfileSuggestions(): List<String> {
        return SettingsManager.getProfileRemarks(
            excludeConfigTypes = setOf(
                EConfigType.CUSTOM,
                EConfigType.CUSTOM_OUTBOUND,
                EConfigType.POLICYGROUP,
                EConfigType.PROXYCHAIN,
            )
        )
    }

    fun loadSubscription(subId: String): SubscriptionItem {
        return MmkvManager.decodeSubscription(subId) ?: SubscriptionItem()
    }

    fun saveSubscription(editSubId: String, subItem: SubscriptionItem) {
        if (TextUtils.isEmpty(subItem.remarks) || subItem.invalidSettings() != null) return

        MmkvManager.encodeSubscription(editSubId, subItem)
        SubscriptionUpdater.syncOne(subId = editSubId)
        SettingsChangeManager.makeSetupGroupTab()
        toastSuccess(R.string.toast_success)
        viewModelScope.launch {
            _viewModelEvent.send(SubEditViewModelEvent.SaveSuccess)
        }
    }

    fun deleteSubscription(editSubId: String) {
        if (editSubId.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                SettingsManager.removeSubscriptionWithDefault(editSubId)
                SettingsChangeManager.makeSetupGroupTab()
                _viewModelEvent.send(SubEditViewModelEvent.DeleteSuccess)
            }
        }
    }

    internal fun saveSubscriptionWithCurrentMetadata(id: String, item: SubscriptionItem) {
        if (isLoading.value) return
        launchLoading {
            try {
                withContext(Dispatchers.IO) {
                    // A refresh can finish after the editor was opened.
                    val current = loadSubscription(id)
                    saveSubscription(id.ifEmpty { Utils.getUuid() }, item.withSubscriptionMetadata(current))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Subscription save failed (group=$id)", e)
                toastError(R.string.toast_failure)
            }
        }
    }
}
