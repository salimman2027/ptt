package com.nq.callptt

import android.app.Application
import com.nq.callptt.comm.CommEngine
import com.nq.callptt.data.AppDatabase
import com.nq.callptt.data.ProfileRepository
import com.nq.callptt.service.Notifications

class NQApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        Notifications.createChannels(this)
    }
}

/** Minimal manual DI container. */
object AppGraph {
    private lateinit var app: Application

    fun init(application: Application) { app = application }

    val db: AppDatabase by lazy { AppDatabase.build(app) }
    val profileRepo: ProfileRepository by lazy { ProfileRepository(db.profileDao()) }
    val engine: CommEngine by lazy { CommEngine(app, profileRepo, db) }
}
