import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.vaultflow.buildlogic.VerifyCoreManifestPermissionsTask
import com.vaultflow.buildlogic.VerifyNoInternetTask
import com.vaultflow.buildlogic.VerifyNoOutboundIntentsTask
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register

plugins {
    id("com.android.application")
}

val verifyNoInternetAll = tasks.register("verifyNoInternet") {
    group = "verification"
    description = "Verifies no variant of androidCore declares android.permission.INTERNET."
}
val verifyCoreManifestPermissionsAll = tasks.register("verifyCoreManifestPermissions") {
    group = "verification"
    description = "H4: every merged-manifest permission of androidCore must be in permission-allowlist.txt (INTERNET never)."
}
val verifyNoOutboundIntentsAll = tasks.register("verifyNoOutboundIntents") {
    group = "verification"
    description = "Verifies no forbidden outbound intents or unallowlisted exported components exist."
}

extensions.configure<ApplicationAndroidComponentsExtension> {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)

        val verifyInternetTask = tasks.register<VerifyNoInternetTask>("verifyNoInternet$capName") {
            group = "verification"
            description = "Verifies ${variant.name} merged manifest has no INTERNET permission."
            this.mergedManifest.set(mergedManifest)
        }
        val verifyOutboundTask = tasks.register<VerifyNoOutboundIntentsTask>("verifyNoOutboundIntents$capName") {
            group = "verification"
            description = "Verifies ${variant.name} has no forbidden outbound intents or exported components."
            this.mergedManifest.set(mergedManifest)
            sourceDir.set(layout.projectDirectory.dir("src/main"))
            allowlistFile.set(layout.projectDirectory.file("outbound-intent-allowlist.txt"))
        }

        val verifyPermissionsTask = tasks.register<VerifyCoreManifestPermissionsTask>("verifyCoreManifestPermissions$capName") {
            group = "verification"
            description = "Verifies ${variant.name} merged manifest declares only allowlisted permissions."
            this.mergedManifest.set(mergedManifest)
            allowlistFile.set(layout.projectDirectory.file("permission-allowlist.txt"))
            applicationId.set(variant.applicationId)
        }

        verifyNoInternetAll.configure { dependsOn(verifyInternetTask) }
        verifyCoreManifestPermissionsAll.configure { dependsOn(verifyPermissionsTask) }
        verifyNoOutboundIntentsAll.configure { dependsOn(verifyOutboundTask) }

        tasks.matching { it.name == "assemble$capName" }.configureEach {
            dependsOn(verifyInternetTask, verifyOutboundTask, verifyPermissionsTask)
        }
    }
}

tasks.named("check") {
    dependsOn(verifyNoInternetAll, verifyNoOutboundIntentsAll, verifyCoreManifestPermissionsAll)
}
