package com.mja.reyamf.manager.core.data.source.local

import com.mja.reyamf.manager.core.data.source.local.room.dao.AppInfoDao
import com.mja.reyamf.manager.core.data.source.local.room.entity.AppInfoEntity
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalDataSource @Inject constructor(
    private val appInfoDao: AppInfoDao
) {
    fun insertAppInfo(appInfo: AppInfoEntity) {
        appInfoDao.insertAppInfo(appInfo)
    }

    fun observeAppInfo(): Flow<List<AppInfoEntity>> =
        appInfoDao.observeAppInfoList()

    fun deleteAppInfo(componentName: String, userId: Int) =
        appInfoDao.deleteAppInfoByKey(componentName, userId)

    /** Rewrites the dock in [list] order; rowid order is what the list query returns. */
    fun replaceAllAppInfo(list: List<AppInfoEntity>) {
        appInfoDao.deleteAllAppInfo()
        appInfoDao.insertAllAppInfo(list)
    }
}
