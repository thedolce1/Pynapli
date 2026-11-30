package com.pynapli.server.swipe

internal const val SWIPE_MIN_RADIUS_METERS = 1_000

// G3-G: the largest DiscoveryRadiusSteps step (500 km), as on the Grid; Swipe and Grid share the steps.
internal const val SWIPE_MAX_RADIUS_METERS = 500_000

// G3-G: a browsed city's deck searches, and relaxes, no farther than this (as before G3-G).
internal const val SWIPE_BROWSE_RELAX_CAP_METERS = 100_000
internal const val SWIPE_MAX_LIMIT = 60
