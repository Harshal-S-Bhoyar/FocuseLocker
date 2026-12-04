package com.focuslock.di

import com.focuslock.data.repository.PageSignalFetcherImpl
import com.focuslock.data.repository.SessionRepository
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.usecase.GetActiveBlockedDomainsUseCase
import com.focuslock.domain.usecase.GetActiveKeywordsUseCase
import com.focuslock.domain.usecase.GetAllBlockedDomainsFlowUseCase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BlockingServiceEntryPoint {
    fun getActiveKeywordsUseCase(): GetActiveKeywordsUseCase
    fun getActiveBlockedDomainsUseCase(): GetActiveBlockedDomainsUseCase
    fun getAllBlockedDomainsFlowUseCase(): GetAllBlockedDomainsFlowUseCase
    fun sessionRepository(): SessionRepository
    fun smartScanUseCase(): com.focuslock.domain.usecase.SmartScanUseCase
    fun keywordScanner(): com.focuslock.domain.usecase.KeywordScanner
    fun okHttpClient(): okhttp3.OkHttpClient
    fun blockingRepository(): com.focuslock.data.repository.BlockingRepository
    fun sessionEnforcementStateStore(): SessionEnforcementStateStore
    fun pageSignalFetcher(): PageSignalFetcherImpl
}
