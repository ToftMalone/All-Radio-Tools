package com.allnetworktools.data

/** Who makes the console a controller is for: it decides the signs on its buttons and where the sticks are. */
enum class PadFamily {
    PlayStation, Xbox, Nintendo, Other;

    companion object {
        /** By the maker of its Bluetooth address, as the public list names it. */
        fun ofMaker(vendor: String?): PadFamily {
            val v = vendor?.lowercase() ?: return Other
            return when {
                v.startsWith("sony") -> PlayStation
                v.startsWith("microsoft") -> Xbox
                v.startsWith("nintendo") -> Nintendo
                else -> Other
            }
        }
    }
}
