pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx\\..*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.testing.*")
                includeGroupByRegex("androidx\\..*")
            }
        }
        mavenCentral()
    }
}
rootProject.name = "Noema"
include(
    ":core-skills", ":core-agent", ":core-storage", ":design-system", ":toolpack-workspace",
    ":toolpack-device", ":toolpack-office", ":toolpack-mcp", ":toolpack-web", ":toolpack-cua", ":toolpack-linux", ":app",
)
