package com.livteam.jsoninja.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.OnboardingService

class StartTutorialAction : DumbAwareAction(LocalizationBundle.messagePointer("settings.onboarding.start.tutorial")) {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<OnboardingService>()?.startTutorial()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.isDisposed == false
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}
