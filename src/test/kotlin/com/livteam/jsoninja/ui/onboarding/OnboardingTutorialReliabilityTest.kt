package com.livteam.jsoninja.ui.onboarding

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.services.OnboardingStateService
import javax.swing.JCheckBox
import javax.swing.JTextArea

class OnboardingTutorialReliabilityTest : BasePlatformTestCase() {
    fun testWelcomeDeliverySurvivesReloadWithoutClaimingAcknowledgement() {
        val initial = OnboardingStateService()
        assertTrue(initial.shouldShowWelcomeNotification)
        initial.markWelcomeNotificationSent()
        val reloaded = OnboardingStateService().apply { loadState(initial.state) }
        assertFalse(reloaded.shouldShowWelcomeNotification)
        assertFalse(reloaded.isWelcomeDialogSeen)
        reloaded.markWelcomeDialogSeen()
        assertTrue(reloaded.isWelcomeDialogSeen)
        assertFalse(reloaded.shouldShowWelcomeNotification)
        val legacy = OnboardingStateService().apply { markWelcomeDialogSeen() }
        assertFalse(legacy.shouldShowWelcomeNotification)
    }

    fun testQueryTutorialUsesActiveEngineExampleAndOnlyShowsMatchingRecording() {
        val examples = mapOf(
            JsonQueryType.JAYWAY_JSONPATH to "$.store.book[0].title",
            JsonQueryType.JMESPATH to "store.book[0].title",
            JsonQueryType.JACKSON_JQ to ".store.book[0].title"
        )
        for ((type, expression) in examples) {
            val step = OnboardingTutorialDialogPresenter.queryStep(type)
            val title = LocalizationBundle.message(step.titleKey)
            val body = LocalizationBundle.message(step.bodyKey)
            assertTrue(body.contains(title))
            assertTrue(body.contains(expression))
            val supplement = OnboardingTutorialStepSupplementProvider.get(step.stepNumber, type)
            assertEquals(type == JsonQueryType.JMESPATH, supplement.imagePath != null)
        }
    }

    fun testFileInstructionsAndExamplesAreReachableWithoutWatchingAnimations() {
        val view = OnboardingTutorialDialogView(testRootDisposable, {}, {}, {})
        val panel = view.createCenterPanel()
        val toggle = UIUtil.findComponentsOfType(panel, JCheckBox::class.java).single()
        val textAreas = UIUtil.findComponentsOfType(panel, JTextArea::class.java)
        for (number in listOf(2, 3, 4, 5)) {
            val supplement = OnboardingTutorialStepSupplementProvider.get(number, JsonQueryType.JAYWAY_JSONPATH)
            val detail = supplement.detailKey?.let { LocalizationBundle.message(it) }
            val before = supplement.beforeKey?.let { LocalizationBundle.message(it) }
            val after = supplement.afterKey?.let { LocalizationBundle.message(it) }
            view.renderStep(number, "$number", "Title", "Body", detail, before, after, supplement.imagePath, null, true, false)
            assertTrue(toggle.isVisible)
            if (!toggle.isSelected) toggle.doClick(0)
            assertTrue("Step $number must fit before layout", panel.minimumSize.height <= panel.preferredSize.height)
            val expected = listOfNotNull(detail, before, after)
            assertTrue(expected.isNotEmpty())
            for (text in expected) {
                val area = textAreas.single { it.text == text }
                assertTrue(area.parent.isVisible)
                assertTrue(area.isFocusable)
            }
        }
    }
}
