package dev.mahlernim.gasselfmeter

/** Bind a confirmation to the connection and meter visible when the dialog opened. */
data class HistoryContext(val provider: String, val contract: String, val meter: String) {
    constructor(profile: Profile) : this(profile.providerId, profile.contract, profile.meter)

    private fun verify(latest: AppData) {
        check(this == HistoryContext(latest.profile)) {
            "계정 또는 계량기가 변경되었어요. 목록을 다시 확인해 주세요."
        }
    }

    fun removePeriod(latest: AppData, period: UsagePeriod): AppData {
        verify(latest)
        check(latest.periods.count { it == period } == 1) {
            "사용 이력을 하나로 확인할 수 없어요. 목록을 다시 확인해 주세요."
        }
        return latest.copy(periods = latest.periods - period)
    }

    fun removeObservation(latest: AppData, observation: Observation): AppData {
        verify(latest)
        check(latest.observations.count { it == observation } == 1) {
            "실측 기록을 하나로 확인할 수 없어요. 목록을 다시 확인해 주세요."
        }
        return latest.copy(observations = latest.observations - observation)
    }
}
