package com.livteam.jsoninja.ui.dialog.loadJson

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.JsoninjaCoroutineScopeService
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiLoadRequest
import javax.swing.JComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoadJsonFromApiDialogPresenter(
    private val project: Project,
    private val onJsonLoaded: (String) -> Unit,
    private val onDialogCloseRequested: () -> Unit,
    private val onLoadingChanged: (Boolean) -> Unit,
    private val onValidationChanged: (ValidationInfo?) -> Unit,
    onLayoutChanged: () -> Unit
) {
    private val view = LoadJsonFromApiDialogView(project)
    private val mapper = service<JsonObjectMapperService>()
    private val historyStorage = ApiRequestHistoryStorage(project)
    private val coroutineScope = project.service<JsoninjaCoroutineScopeService>().createChildScope()

    @Volatile
    private var isDisposed = false
    private var isLoading = false
    private var activeRequestJob: Job? = null
    private var secretLoadJob: Job? = null
    @Volatile
    private var requestSequence = 0L
    private var historyItems: List<StoredApiRequestHistoryItem> = emptyList()
    private var historySequence = 0L
    private var restoredHistoryItem: StoredApiRequestHistoryItem? = null
    private var lastErrorResponseJson: String? = null
    private var followRedirects = true

    init {
        view.setOnInputsChanged {
            if (isDisposed) return@setOnInputsChanged
            secretLoadJob?.cancel()
            if (!isLoading) {
                clearErrors()
                updateSummary()
            }
        }
        view.setOnHistoryUrlSelected(::applyHistorySelection)
        view.setOnHistoryResetRequested {
            if (isDisposed || isLoading) return@setOnHistoryResetRequested
            val confirmed = historyItems.takeIf { it.isNotEmpty() }
            if (view.confirmHistoryReset(confirmed == null) && !isDisposed && !isLoading) {
                secretLoadJob?.cancel()
                refreshHistory { historyStorage.clearHistory(confirmed) }
            }
        }
        view.setOnCurlPasted(::applyCurlCommand)
        view.setOnOpenErrorResponseRequested {
            val errorJson = lastErrorResponseJson ?: return@setOnOpenErrorResponseRequested
            onJsonLoaded(errorJson)
            onDialogCloseRequested()
        }
        view.setOnLayoutChanged(onLayoutChanged)
    }

    fun getComponent(): JComponent {
        val component = view.component
        refreshHistory()
        updateSummary()
        return component
    }

    private fun refreshHistory(beforeLoad: () -> Unit = {}) {
        val sequence = ++historySequence
        coroutineScope.launch {
            val history = withContext(Dispatchers.IO) {
                beforeLoad()
                historyStorage.loadHistoryOrNull()
            }
            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (isDisposed || project.isDisposed || historySequence != sequence) return@withContext
                setHistory(history)
            }
        }
    }

    private fun setHistory(items: List<StoredApiRequestHistoryItem>?) {
        historySequence++
        historyItems = items.orEmpty()
        view.setHistoryUrls(historyItems.map { it.displayLabel })
        view.setHistoryResetVisible(items == null || items.isNotEmpty())
    }

    fun getPreferredFocusedComponent(): JComponent = view.getRequestUrlComponent()

    fun dispose() {
        isDisposed = true
        activeRequestJob?.cancel()
        coroutineScope.cancel()
        view.dispose()
    }

    fun handleSendOrCancelRequested() {
        if (isDisposed) return
        if (isLoading) {
            requestSequence++
            activeRequestJob?.cancel()
            activeRequestJob = null
            setLoading(false)
            return
        }
        handleSendRequested()
    }

    fun handleSendRequested() {
        if (isDisposed || isLoading || !view.commitHeaderEdit()) return
        clearErrors()
        val request = buildApiLoadRequest()
        val validationInfo = validateApiLoadRequest(request)
        if (validationInfo != null) {
            onValidationChanged(validationInfo)
            return
        }

        if (restoredHistoryItem?.requiresConfirmation(request) == true) {
            if (!view.confirmIncompleteRequest()) return
            if (isDisposed || project.isDisposed || isLoading || request != buildApiLoadRequest()) return
        }

        secretLoadJob?.cancel()
        val currentSequence = ++requestSequence
        setLoading(true)
        activeRequestJob = coroutineScope.launch {
            val result = try {
                val response = ApiRequestTransport.send(request)
                withContext(Dispatchers.Default) { classifyApiResponse(response, mapper) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (error: ApiTransferException) {
                ApiLoadResult(error.status, null, transferErrorMessage(error))
            } catch (error: Exception) {
                // URI, HTTP and parser exception messages can contain credentials or response data.
                ApiLoadResult(null, null, LocalizationBundle.message("dialog.load.json.api.error.request.failed", error.javaClass.simpleName))
            }
            val history = if (result.error == null) {
                withContext(Dispatchers.IO) {
                    historyStorage.saveRequest(request) {
                        ensureActive()
                        if (isDisposed || project.isDisposed || currentSequence != requestSequence) throw CancellationException()
                    }
                }
            } else null

            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (isDisposed || project.isDisposed || currentSequence != requestSequence) return@withContext
                activeRequestJob = null
                setLoading(false)
                if (result.error != null) {
                    showRequestError(result.error, result.json)
                    return@withContext
                }
                history?.let(::setHistory)
                try {
                    onJsonLoaded(requireNotNull(result.json))
                    onDialogCloseRequested()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (cancelled: ProcessCanceledException) {
                    throw cancelled
                } catch (error: Exception) {
                    showRequestError(
                        LocalizationBundle.message("dialog.load.json.api.response.unreadable", result.status.toString(), error.javaClass.simpleName),
                        result.json,
                    )
                }
            }
        }
    }

    private fun applyHistorySelection(selectedUrl: String) {
        if (isDisposed || isLoading) return
        val matched = historyItems.firstOrNull { it.displayLabel == selectedUrl } ?: return
        val restored = historyStorage.toApiLoadRequest(matched)
        applyRequest(restored, matched)
        if (restored.authorizationType == ApiAuthorizationType.NONE) return
        secretLoadJob = coroutineScope.launch {
            val secrets = withContext(Dispatchers.IO) { historyStorage.loadSecrets(matched) }
            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (isDisposed || project.isDisposed || isLoading || buildApiLoadRequest() != restored) return@withContext
                view.setSecretCredentials(secrets)
                onValidationChanged(null)
                updateSummary()
            }
        }
    }

    private fun applyCurlCommand(rawCurl: String) {
        if (isDisposed || isLoading) return
        val parsed = CurlCommandParser.parse(rawCurl)
        if (parsed == null || validateApiLoadRequest(parsed) != null) {
            onValidationChanged(ValidationInfo(LocalizationBundle.message("dialog.load.json.api.error.curl.invalid"), view.getRequestUrlComponent()))
            return
        }
        applyRequest(parsed)
    }

    private fun applyRequest(request: ApiLoadRequest, historyItem: StoredApiRequestHistoryItem? = null) {
        secretLoadJob?.cancel()
        clearErrors()
        restoredHistoryItem = historyItem
        followRedirects = request.followRedirects
        view.applyRequest(request)
        updateSummary()
    }

    private fun clearErrors() {
        onValidationChanged(null)
        lastErrorResponseJson = null
        view.clearRequestError()
    }

    private fun setLoading(isLoading: Boolean) {
        this.isLoading = isLoading
        view.setLoading(isLoading)
        onLoadingChanged(isLoading)
        updateSummary()
    }

    private fun showRequestError(message: String, jsonErrorBody: String?) {
        lastErrorResponseJson = jsonErrorBody
        view.showRequestError(message, canOpenResponseInTab = !jsonErrorBody.isNullOrBlank())
    }

    private fun updateSummary() {
        val request = buildApiLoadRequest()
        val authorization = when (request.authorizationType) {
            ApiAuthorizationType.NONE -> if (request.hasAuthorizationHeader) {
                LocalizationBundle.message("dialog.load.json.api.auth.header")
            } else LocalizationBundle.message("dialog.load.json.api.auth.none")
            ApiAuthorizationType.BASIC -> LocalizationBundle.message("dialog.load.json.api.auth.basic")
            ApiAuthorizationType.BEARER -> LocalizationBundle.message("dialog.load.json.api.auth.bearer")
        }
        val summary = when {
            isLoading -> LocalizationBundle.message("dialog.load.json.api.loading")
            request.requestUrl.isNotBlank() && validateApiLoadRequest(request) != null -> LocalizationBundle.message("dialog.load.json.api.summary.invalid")
            else -> LocalizationBundle.message("dialog.load.json.api.summary", request.requestMethod.name, authorization)
        }
        view.setSummary(summary)
    }

    private fun buildApiLoadRequest(): ApiLoadRequest {
        val method = view.getSelectedRequestMethod()
        val auth = view.getSelectedAuthorizationType()
        return ApiLoadRequest(
            requestMethod = method,
            requestUrl = view.getRequestUrlText(),
            authorizationType = auth,
            basicUsername = if (auth == ApiAuthorizationType.BASIC) view.getBasicUsernameText() else "",
            basicPassword = if (auth == ApiAuthorizationType.BASIC) view.getBasicPasswordText() else "",
            bearerToken = if (auth == ApiAuthorizationType.BEARER) view.getBearerTokenText() else "",
            requestBodyText = if (method.supportsRequestBody) view.getRequestBodyText() else "",
            headers = view.getHeaders(),
            followRedirects = followRedirects,
        )
    }

    private fun validateApiLoadRequest(request: ApiLoadRequest): ValidationInfo? {
        if (request.requestUrl.isBlank()) {
            return ValidationInfo(LocalizationBundle.message("dialog.load.json.api.error.url.empty"), view.getRequestUrlComponent())
        }
        if (ApiRequestTransport.parseHttpUri(request.requestUrl) == null) {
            return ValidationInfo(LocalizationBundle.message("dialog.load.json.api.error.url.invalid"), view.getRequestUrlComponent())
        }
        if (!ApiRequestTransport.hasValidHeaders(request)) {
            return ValidationInfo(LocalizationBundle.message("dialog.load.json.api.error.headers.invalid"), view.getHeadersComponent())
        }
        when (request.authorizationType) {
            ApiAuthorizationType.BASIC -> {
                if (request.basicUsername.isBlank()) {
                    return ValidationInfo(
                        LocalizationBundle.message("dialog.load.json.api.error.auth.basic.username.empty"),
                        view.getBasicUsernameComponent()
                    )
                }
                if (':' in request.basicUsername || request.basicUsername.any { it.isISOControl() }) {
                    return ValidationInfo(
                        LocalizationBundle.message("dialog.load.json.api.error.auth.basic.username.invalid"),
                        view.getBasicUsernameComponent()
                    )
                }
                if (request.basicPassword.isEmpty()) {
                    return ValidationInfo(
                        LocalizationBundle.message("dialog.load.json.api.error.auth.basic.password.empty"),
                        view.getBasicPasswordComponent()
                    )
                }
            }
            ApiAuthorizationType.BEARER -> {
                if (request.bearerToken.isEmpty() || request.bearerToken.any { it !in '!'..'~' }) {
                    return ValidationInfo(
                        LocalizationBundle.message("dialog.load.json.api.error.auth.bearer.token.empty"),
                        view.getBearerTokenComponent()
                    )
                }
            }
            ApiAuthorizationType.NONE -> Unit
        }
        return null
    }

    private fun transferErrorMessage(error: ApiTransferException): String {
        val reason = when (error.reason) {
            ApiTransferException.Reason.TOO_LARGE -> LocalizationBundle.message("dialog.load.json.api.error.size", ApiRequestTransport.MAX_SIZE_MIB)
            ApiTransferException.Reason.TIMEOUT -> LocalizationBundle.message("dialog.load.json.api.error.timeout")
            ApiTransferException.Reason.UNSUPPORTED_ENCODING -> LocalizationBundle.message("dialog.load.json.api.error.encoding")
            ApiTransferException.Reason.CONNECTION -> LocalizationBundle.message("dialog.load.json.api.error.connection")
        }
        return if (error.status != null) LocalizationBundle.message("dialog.load.json.api.response.unreadable", error.status, reason) else reason
    }
}

internal data class ApiLoadResult(val status: Int?, val json: String?, val error: String?)

internal fun classifyApiResponse(response: ApiHttpResponse, mapper: JsonObjectMapperService): ApiLoadResult {
    val status = response.status
    val json = response.body.takeIf { mapper.isValidJsonTokenStream(it) }
    val error = when {
        status !in 200..299 -> LocalizationBundle.message("dialog.load.json.api.error.http.status", status)
        response.body.isBlank() -> LocalizationBundle.message("dialog.load.json.api.response.empty", status)
        json == null -> LocalizationBundle.message("dialog.load.json.api.response.invalid", status)
        else -> null
    }
    return ApiLoadResult(status, json, error)
}
