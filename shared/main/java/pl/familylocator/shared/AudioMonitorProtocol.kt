package pl.familylocator.shared

object AudioMonitorProtocol {
    const val COMMAND_REQUEST = "AUDIO_MONITOR_REQUEST"
    const val COMMAND_STOP = "AUDIO_MONITOR_STOP"
    const val STATUS_REQUESTED = "REQUESTED"
    const val STATUS_ACCEPTED = "ACCEPTED"
    const val STATUS_CONNECTING = "CONNECTING"
    const val STATUS_ACTIVE = "ACTIVE"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_STOPPED = "STOPPED"
    const val STATUS_DECLINED = "DECLINED"
}
