package com.configdirector

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class EvaluationReasonTest {

    @Test
    fun `holds the reasons every SDK has, spelled the same way`() {
        assertThat(EvaluationReason.entries.map { it.wireName }).containsExactly(
            "found-match",
            "rollout-skipped-no-identifier",
            "prerequisite-not-met",
            "config-state-missing",
            "client-not-ready",
            "type-mismatch",
            "value-missing",
            "invalid-number",
            "invalid-json",
            "invalid-boolean",
            "cached",
        )
    }

    @Test
    fun `spells a skipped rollout the way the other SDKs do`() {
        assertThat(EvaluationReason.ROLLOUT_SKIPPED_NO_IDENTIFIER.wireName).isEqualTo("rollout-skipped-no-identifier")
    }
}
