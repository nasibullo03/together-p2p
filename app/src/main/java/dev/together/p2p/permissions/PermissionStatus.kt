package dev.together.p2p.permissions

data class PermissionStatus(
    val fineLocation: Boolean,
    val coarseLocation: Boolean,
    val backgroundLocation: Boolean,
    val notifications: Boolean,
    val activityRecognition: Boolean,
    val batteryOptimizationIgnored: Boolean,
)
