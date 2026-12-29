package com.neuroverse.app.di

import com.neuroverse.app.data.repository.AnimeRepositoryImpl
import com.neuroverse.app.data.repository.DownloadRepositoryImpl
import com.neuroverse.app.data.repository.WatchLaterRepositoryImpl
import com.neuroverse.app.data.repository.WatchProgressRepositoryImpl
import com.neuroverse.app.data.repository.CombinedSubtitleRepository
import com.neuroverse.app.domain.repository.SubtitleRepository
import com.neuroverse.app.data.extensions.ExtensionRepositoryImpl
import com.neuroverse.app.domain.repository.AnimeRepository
import com.neuroverse.app.domain.repository.DownloadRepository
import com.neuroverse.app.domain.repository.ExtensionRepository
import com.neuroverse.app.domain.repository.WatchLaterRepository
import com.neuroverse.app.domain.repository.WatchProgressRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    abstract fun bindAnimeRepository(
        animeRepositoryImpl: AnimeRepositoryImpl
    ): AnimeRepository

    @Binds
    abstract fun bindWatchLaterRepository(
        watchLaterRepositoryImpl: WatchLaterRepositoryImpl
    ): WatchLaterRepository

    @Binds
    abstract fun bindDownloadRepository(
        downloadRepositoryImpl: DownloadRepositoryImpl
    ): DownloadRepository

    @Binds
    abstract fun bindExtensionRepository(
        extensionRepositoryImpl: ExtensionRepositoryImpl
    ): ExtensionRepository

    @Binds
    abstract fun bindWatchProgressRepository(
        watchProgressRepositoryImpl: WatchProgressRepositoryImpl
    ): WatchProgressRepository

    @Binds
    abstract fun bindSubtitleRepository(
        combinedSubtitleRepository: CombinedSubtitleRepository
    ): SubtitleRepository
}
