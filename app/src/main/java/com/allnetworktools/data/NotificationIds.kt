package com.allnetworktools.data

/**
 * Every notification number of the app, gathered here so that each stays unique: two tools sharing one replace each
 * other's notification, and one of them loses its Stop button. NotificationIdsTest looks for duplicates.
 */
internal object NotificationIds {
    const val HANDOVER = 42
    const val DRONES = 44
    const val CELL_WATCH = 46
    const val GLASSES = 47
    const val WARDRIVE = 48
    const val DRIVE_TEST = 61
    const val SDR_SESSION = 4710
    const val SDR_LOST = 4711
    const val GLASSES_ALERT = 22_000
    /** The first of the cell watch's alerts, one number per kind of sign. */
    const val CELL_ALERTS = 30_000
    /** The first of the drone alerts, one number per drone: the last one, 0xFFFF further, is the highest of the app. */
    const val DRONE_ALERTS = 100_000
}

/**
 * Every PendingIntent request code of the app, each unique: Android ignores the extras when it compares two of them, so
 * two "open the app" intents with one code are the same, and the last made decides which tool both open. The update's
 * install session is not here: it uses its session number, on a receiver of its own.
 */
internal object RequestCodes {
    const val HANDOVER_OPEN = 0
    const val HANDOVER_STOP = 1
    const val DRONES_OPEN = 4
    const val DRONES_STOP = 5
    const val CELL_WATCH_OPEN = 8
    const val CELL_WATCH_STOP = 9
    const val GLASSES_OPEN = 18
    const val GLASSES_STOP = 19
    const val SDR_SESSION_OPEN = 20
    const val SDR_SESSION_STOP = 21
    const val DRIVE_TEST_STOP = 22
    const val DRIVE_TEST_OPEN = 23
    const val WARDRIVE_OPEN = 24
    const val WARDRIVE_STOP = 25
    const val SDR_LOST_OPEN = 26
    const val USB_PERMISSION = 27
}
