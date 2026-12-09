package app.pocketpilot.di

import app.pocketpilot.core.automation.RuleStore
import app.pocketpilot.onboarding.OnboardingStore
import app.pocketpilot.server.LocalTokenStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * What the emulator tests (app/src/androidTest) read from the running app: the local MCP token, the rules and the
 * onboarding state. Only code in the app's own process can reach it, as with any other singleton.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface InstrumentationAccess {
    fun localTokens(): LocalTokenStore

    fun ruleStore(): RuleStore

    fun onboarding(): OnboardingStore
}
