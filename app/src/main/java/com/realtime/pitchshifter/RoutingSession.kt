package com.realtime.pitchshifter

/** Shared by the activity and floating controls in the app process. */
internal object RoutingSession {
    @Volatile var service: IRoutingService? = null
}
