package ir.night.guard

import android.app.Application

/**
 * Lightweight Application entry point.
 * Policy reconciliation and prayer refresh run lazily when triggered by activities or receivers.
 */
class GuardApp : Application()