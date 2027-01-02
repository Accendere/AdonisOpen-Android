/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linhome.webhooks

import org.junit.Assert.assertEquals
import org.junit.Test
import org.linhome.webhooks.AutoApply.Step
import org.linhome.webhooks.AutoApply.Told

class AutoApplyTest {
    @Test
    fun aPushIsAppliedWithoutAsking() {
        assertEquals(Step.APPLY, AutoApply.step(enabled = true, busy = false, told = Told.NO, fresh = true))
    }

    @Test
    fun duringACallItWaitsAndIsAppliedAfterwards() {
        assertEquals(Step.WAIT, AutoApply.step(enabled = true, busy = true, told = Told.NO, fresh = true))
        assertEquals(Step.WAIT, AutoApply.step(enabled = true, busy = true, told = Told.NO, fresh = false))
        assertEquals(Step.APPLY, AutoApply.step(enabled = true, busy = false, told = Told.NO, fresh = false))
    }

    @Test
    fun withTheSettingOffThePersonIsAskedAtOnceAndOnlyOnce() {
        assertEquals(Step.ASK, AutoApply.step(enabled = false, busy = false, told = Told.NO, fresh = true))
        assertEquals("as before the setting existed", Step.ASK, AutoApply.step(enabled = false, busy = true, told = Told.NO, fresh = true))
        assertEquals(Step.NOTHING, AutoApply.step(enabled = false, busy = false, told = Told.SETTING_OFF, fresh = false))
    }

    @Test
    fun whatWasWaitingWhenTheSettingIsTurnedOffIsAskedAbout() {
        assertEquals(Step.ASK, AutoApply.step(enabled = false, busy = false, told = Told.NO, fresh = false))
    }

    @Test
    fun turningTheSettingOnAppliesWhatWasOnlyAskedBecauseItWasOff() {
        assertEquals(Step.APPLY, AutoApply.step(enabled = true, busy = false, told = Told.SETTING_OFF, fresh = false))
        assertEquals(Step.NOTHING, AutoApply.step(enabled = true, busy = false, told = Told.NEEDS_THEM, fresh = false))
    }

    @Test
    fun aPushThatNeededThePersonIsLookedAtAgainWhenSentAgain() {
        assertEquals(Step.APPLY, AutoApply.step(enabled = true, busy = false, told = Told.NEEDS_THEM, fresh = true))
    }
}
