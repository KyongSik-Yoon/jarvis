package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Test

class CellTest {
    private val cell = Cell(
        trigger = "timer", screenOn = false, locked = true, appVisible = false,
        micService = true, assistant = false, defaultRecognizer = true, target = Soksak.LAB,
    )

    @Test fun aLogLineNamesEveryConditionOfTheCell() {
        assertEquals(
            "trigger=timer screen=off locked=y visible=n micService=y assistant=n defaultRecognizer=y target=.lab",
            cell.describe(),
        )
    }

    @Test fun theDailySoksakIsCalledMain() {
        assertEquals(
            "trigger=button screen=on locked=n visible=y micService=n assistant=y defaultRecognizer=n target=(main)",
            cell.copy(
                trigger = "button", screenOn = true, locked = false, appVisible = true,
                micService = false, assistant = true, defaultRecognizer = false, target = Soksak.MAIN,
            ).describe(),
        )
    }
}
