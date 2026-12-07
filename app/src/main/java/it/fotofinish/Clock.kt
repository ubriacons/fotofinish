package it.fotofinish

import android.os.SystemClock

/** Orologio locale unico del dispositivo: elapsedRealtime in nanosecondi. */
object Clock {
    fun now(): Long = SystemClock.elapsedRealtimeNanos()
}
