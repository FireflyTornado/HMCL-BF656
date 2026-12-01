import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Jar
import org.jackhuang.hmcl.gradle.utils.OfficialBuildVerifier
import java.util.Properties

// Private key bytes are never registered as Gradle inputs or written to a build cache.
val signingKeyLocation = System.getenv("HMCL_SIGNATURE_KEY")?.trim()?.takeIf { it.isNotEmpty() }
val signingPublicKey = file("src/main/resources/assets/hmcl_signature_publickey.der")
val signingConfig = Properties().also { config ->
    rootProject.file("config/bf656.properties").reader(Charsets.UTF_8).use { config.load(it) }
}
val updateRequiresSignature = !signingConfig.getProperty("update.url", "").isBlank()

val missingSigningKeyMessage = "BF656 signed release requires HMCL_SIGNATURE_KEY pointing to an external PKCS#8 DER private key"

fun validateSigningKey() {
    val location = signingKeyLocation
    if (location == null) {
        check(!updateRequiresSignature) { missingSigningKeyMessage }
        return
    }
    val privateFile = rootProject.file(location).canonicalFile
    check(!privateFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())) {
        "BF656 update private keys must be stored outside the source repository"
    }
    check(privateFile.isFile) { "HMCL_SIGNATURE_KEY does not point to an existing private key file" }
    check(OfficialBuildVerifier.matchesSigningKey(signingPublicKey.toPath(), privateFile.toPath())) {
        "HMCL_SIGNATURE_KEY does not match the bundled BF656 public key"
    }
}

val validateBF656SigningKey = tasks.register("validateBF656SigningKey") {
    group = "verification"
    description = "Validates any supplied BF656 signing key; enabled update sources require a key."
    doNotTrackState("Signing credentials must be checked each time without storing private key inputs")
    doLast { validateSigningKey() }
}

val requireBF656ReleaseSigningKey = tasks.register("requireBF656ReleaseSigningKey") {
    group = "verification"
    description = "Requires a private key matching the bundled BF656 public key before a release."
    dependsOn(validateBF656SigningKey)
    doNotTrackState("Every signed release must validate the available key, including incremental builds")
    doLast { check(signingKeyLocation != null) { missingSigningKeyMessage } }
}

val requireBF656ReleaseServices = tasks.register("requireBF656ReleaseServices") {
    group = "verification"
    description = "Rejects BF656 release builds that cannot support Microsoft account sign-in."
    doNotTrackState("Every release must validate its process-provided service configuration")
    doLast {
        check(!System.getenv("MICROSOFT_AUTH_ID").isNullOrBlank()) {
            "BF656 release requires MICROSOFT_AUTH_ID. Use Build-BF656Signed.ps1 with the external service settings."
        }
    }
}

val signedLauncherJar = tasks.named<Jar>("shadowJar") {
    dependsOn(validateBF656SigningKey)
    mustRunAfter(requireBF656ReleaseSigningKey)
    mustRunAfter(requireBF656ReleaseServices)
    inputs.property("bf656.signing.enabled", signingKeyLocation != null)
    // A new or changed local key must never silently reuse an artifact from an earlier build.
    outputs.upToDateWhen { signingKeyLocation == null }
    outputs.doNotCacheIf("Signed artifacts depend on a local private key") { signingKeyLocation != null }
}.flatMap { it.archiveFile }

val signingSourceSets = extensions.getByType<SourceSetContainer>()
val verifyBF656SignedArtifacts = tasks.register<JavaExec>("verifyBF656SignedArtifacts") {
    group = "verification"
    description = "Verifies actual JAR/EXE/SH signatures and rejects tampered, unsigned, and foreign-key packages."
    dependsOn(requireBF656ReleaseSigningKey, requireBF656ReleaseServices, tasks.named("makeExecutables"), tasks.named("testClasses"))
    // Production classes and the trust root must come from the actual signed JAR, not build/classes.
    classpath = files(signingSourceSets.named("test").map { it.output }, signedLauncherJar)
    mainClass.set("org.jackhuang.hmcl.upgrade.BF656SignatureVerification")
    val reportDirectory = layout.buildDirectory.dir("reports/bf656-signing")
    workingDir(reportDirectory)
    doFirst {
        reportDirectory.get().asFile.mkdirs()
        val jar = signedLauncherJar.get().asFile
        setArgs(listOf(jar.absolutePath,
            jar.resolveSibling(jar.nameWithoutExtension + ".exe").absolutePath,
            jar.resolveSibling(jar.nameWithoutExtension + ".sh").absolutePath,
            signingPublicKey.absolutePath, reportDirectory.get().asFile.absolutePath))
    }
}

tasks.register("bf656SignedRelease") {
    group = "build"
    description = "Builds a BF656 release only when the key matches and every signature check passes."
    dependsOn(verifyBF656SignedArtifacts)
}
