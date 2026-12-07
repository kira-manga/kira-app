package me.manga.kira.crash

/**
 * Qualification-lane no-op for [setupCrashlytics].
 *
 * Compiled ONLY when `-PkiraQualificationNoCrashlytics=true` is set (Linux/xtool qualification
 * builds). It replaces `src/iosCrashlytics/kotlin/.../CrashSetup.kt`, which wires CrashKiOS —
 * CrashKiOS links against the Firebase Crashlytics binary, and a host build without SwiftPM
 * cannot provide it.
 *
 * This is behaviour-neutral for the configuration it is used in: the Swift host calls
 * `CrashSetupKt.setupCrashlytics()` only inside `#if !DEBUG && canImport(FirebaseCore)`, so an
 * ordinary Debug build (the app's own "Run" configuration and the qualification build) never
 * installs the handler either. Release/TestFlight builds keep the real implementation.
 */
fun setupCrashlytics() = Unit
