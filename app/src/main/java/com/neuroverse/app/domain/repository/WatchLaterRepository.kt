package com.neuroverse.app.domain.repository

import com.neuroverse.app.data.local.entity.WatchLaterEntity
import kotlinx.coroutines.flow.Flow

interface WatchLaterRepository {
    fun getWatchLaterList(): Flow<List<WatchLaterEntity>>
    fun isWatchLater(id: Int): Flow<Boolean>
    suspend fun addToWatchLater(item: WatchLaterEntity)
    suspend fun removeFromWatchLater(item: WatchLaterEntity)
    suspend fun removeFromWatchLaterById(id: Int)
}
