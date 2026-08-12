package com.mooshim.mooshimeter

import android.app.Application
import android.util.Log
import com.mooshim.meter.protocol.MeterLog
import com.mooshim.mooshimeter.device.MeterRepository

/**
 * Owns the meter repository for the life of the process.
 *
 * The Java kept connections in a static map on an Activity subclass, which is why the meter
 * screen was littered with null checks. Application-scoped ownership makes rotation and
 * back-stack navigation uneventful.
 */
class MooshimeterApplication : Application() {

    val repository: MeterRepository by lazy { MeterRepository(this) }

    override fun onCreate() {
        super.onCreate()
        // :protocol cannot see android.util.Log, so it logs through this seam.
        MeterLog.current = object : MeterLog {
            override fun d(tag: String, message: String) { Log.d(tag, message) }
            override fun w(tag: String, message: String) { Log.w(tag, message) }
            override fun e(tag: String, message: String, error: Throwable?) {
                Log.e(tag, message, error)
            }
        }
    }
}
