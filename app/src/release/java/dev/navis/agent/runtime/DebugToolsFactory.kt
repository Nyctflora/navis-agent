package dev.navis.agent.runtime

import androidx.compose.runtime.Composable
import dev.navis.agent.coordinator.CoordinatorHooks
import dev.navis.agent.coordinator.NoOpCoordinatorHooks
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.TaskGoal

/**
 * Release-build implementation.
 * Demo planner, detailed observation viewer, and fault injection lab are excluded at compile time.
 */
object DebugToolsFactory {
    fun create(): DebugToolsContract = ReleaseToolsStub
}

private object ReleaseToolsStub : DebugToolsContract {
    override val isDebugToolsEnabled: Boolean = false
    override fun createDemoGoal(): TaskGoal? = null
    override fun createDemoPlanner(): Planner? = null
    override fun getCoordinatorHooks(): CoordinatorHooks = NoOpCoordinatorHooks

    @Composable
    override fun DebugLabContent(runtime: NavisRuntime) = Unit
}
