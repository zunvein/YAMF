package com.mja.reyamf.manager.core.data.source.local.room.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.mja.reyamf.manager.core.data.source.local.room.entity.AppInfoEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AppInfoDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAppInfo(appInfo: AppInfoEntity)

    /**
     * Live list, oldest pin first. Room re-runs this on every write, which is what makes a
     * freshly pinned app show up in the sidebar without restarting anything.
     */
    @Query("SELECT * FROM sidebarApp ORDER BY rowid ASC")
    fun observeAppInfoList(): Flow<List<AppInfoEntity>>

    /**
     * Delete by key, not by entity. The old @Delete compared the Parcel blob of ActivityInfo,
     * which never matches the round-tripped row, so unpinning silently deleted nothing.
     */
    @Query("DELETE FROM sidebarApp WHERE componentName = :componentName AND userId = :userId")
    fun deleteAppInfoByKey(componentName: String, userId: Int)

    /**
     * Reordering rewrites the table: the dock order is rowid order, so the new order is only
     * guaranteed if the rows are inserted again in that order.
     */
    @Query("DELETE FROM sidebarApp")
    fun deleteAllAppInfo()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAllAppInfo(list: List<AppInfoEntity>)
}
