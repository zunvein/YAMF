package com.mja.reyamf.manager.core.repository

import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.manager.core.data.source.local.LocalDataSource
import com.mja.reyamf.manager.core.domain.repository.IReyamfRepository
import com.mja.reyamf.manager.utils.DataMapper
import com.mja.reyamf.xposed.utils.componentName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

class ReyamfRepository @Inject constructor(
    private val localDataSource: LocalDataSource
) : IReyamfRepository {
    override fun insertAppInfo(appInfo: AppInfo) {
        CoroutineScope(Dispatchers.IO).launch {
            localDataSource.insertAppInfo(DataMapper.appInfoToEntity(appInfo))
        }
    }

    override fun getAppInfoList(): Flow<List<AppInfo>> =
        localDataSource.observeAppInfo().map { list ->
            list.map { DataMapper.appInfoEntityToModel(it) }
        }

    override fun deleteAppInfo(appInfo: AppInfo) {
        CoroutineScope(Dispatchers.IO).launch {
            localDataSource.deleteAppInfo(
                appInfo.activityInfo.componentName.flattenToString(),
                appInfo.userId
            )
        }
    }

    override fun reorderAppInfo(ordered: List<AppInfo>) {
        CoroutineScope(Dispatchers.IO).launch {
            localDataSource.replaceAllAppInfo(ordered.map { DataMapper.appInfoToEntity(it) })
        }
    }
}
