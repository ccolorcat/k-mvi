import org.gradle.api.artifacts.component.ModuleComponentSelector

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

redirectToLocal()

fun redirectToLocal() {
    for (child in subprojects) {
        child.configurations.all {
            resolutionStrategy.dependencySubstitution {
                all {
                    val selector = requested as? ModuleComponentSelector
                    if (selector?.group == libs.versions.groupId.get()) {
                        val project = project(":${selector.module}")
                        useTarget(project)
                        println("replace $selector with $project")
                    }
                }
            }
        }
    }
}
