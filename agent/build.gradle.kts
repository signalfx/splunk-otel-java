import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.github.jk1.license.filter.LicenseBundleNormalizer
import com.github.jk1.license.render.InventoryMarkdownReportRenderer
import org.gradle.api.artifacts.ModuleVersionIdentifier
import org.spdx.sbom.gradle.SpdxSbomTask
import org.spdx.sbom.gradle.extensions.DefaultSpdxSbomTaskExtension
import java.net.URI
import java.util.UUID

plugins {
  id("maven-publish")
  id("signing")
  id("splunk.shadow-conventions")
  id("com.github.jk1.dependency-license-report")
  id("org.spdx.sbom")
}

base.archivesName.set("splunk-otel-javaagent")

java {
  withJavadocJar()
  withSourcesJar()
}

// this configuration collects libs that will be placed in the bootstrap classloader
val bootstrapLibs = configurations.create("bootstrapLibs") {
  isCanBeResolved = true
  isCanBeConsumed = false
}
// this configuration collects libs that will be placed in the agent classloader, isolated from the instrumented application code
val javaagentLibs = configurations.create("javaagentLibs") {
  isCanBeResolved = true
  isCanBeConsumed = false
}
// this configuration stores the upstream agent dep that's extended by this project
val upstreamAgent = configurations.create("upstreamAgent") {
  isCanBeResolved = true
  isCanBeConsumed = false
}
val upstreamSbom = configurations.create("upstreamSbom") {
  isCanBeResolved = true
  isCanBeConsumed = false
}

val licenseReportDependencies = configurations.create("licenseReportDependencies") {
  extendsFrom(bootstrapLibs)
  extendsFrom(javaagentLibs)
}

val otelInstrumentationVersion: String = rootProject.extra["otelInstrumentationVersion"] as String

dependencies {
  add("upstreamAgent", platform(project(":dependencyManagement")))
  bootstrapLibs(project(":bootstrap"))

  javaagentLibs(project(":custom"))
  javaagentLibs(project(":opamp"))
  javaagentLibs(project(":profiler"))

  upstreamAgent("io.opentelemetry.javaagent:opentelemetry-javaagent")
  upstreamSbom("io.opentelemetry.javaagent:opentelemetry-javaagent") {
    isTransitive = false
    artifact {
      classifier = "spdx"
      extension = "json"
      type = "json"
    }
  }
}

val javaagentDependencies = dependencies

spdxSbom {
  targets {
    create("splunk-otel-javaagent") {
      configurations.set(listOf(bootstrapLibs.name, javaagentLibs.name, upstreamAgent.name))
      outputFile.set(layout.buildDirectory.file("sbom/splunk-dependencies.spdx.json"))
      scm {
        uri.set("https://github.com/signalfx/splunk-otel-java")
        revision.set(
          providers.environmentVariable("CI_COMMIT_SHA")
            .orElse(providers.environmentVariable("GITHUB_SHA"))
            .orElse(providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText.map { it.trim() })
        )
      }
      document {
        name.set("splunk-otel-javaagent")
        packageSupplier.set("Organization: Splunk Inc.")
        namespace.set("https://github.com/signalfx/splunk-otel-java/spdx/" + UUID.randomUUID())
      }
    }
  }
}

val splunkSbom = tasks.named<SpdxSbomTask>("spdxSbomForSplunk-otel-javaagent") {
  taskExtension.set(object : DefaultSpdxSbomTaskExtension() {
    // Describe public artifacts even when CI resolves them through a repository mirror.
    override fun mapRepoUri(original: URI?, moduleId: ModuleVersionIdentifier): URI = URI.create(if (moduleId.version.endsWith("-SNAPSHOT")) {
      "https://central.sonatype.com/repository/maven-snapshots/"
    } else {
      "https://repo.maven.apache.org/maven2/"
    })
  })
}

val upstreamJarArtifact = upstreamAgent.incoming.artifacts.resolvedArtifacts.map { it.single() }
val upstreamSbomArtifact = upstreamSbom.incoming.artifacts.resolvedArtifacts.map { it.single() }
val agentSbom = tasks.register<MergeSpdxSbomTask>("mergeSpdxSbom") {
  distributionSbom.set(splunkSbom.flatMap { it.outputFile })
  supplierSbom.set(layout.file(upstreamSbomArtifact.map { it.file }))
  supplierJar.set(layout.file(upstreamJarArtifact.map { it.file }))
  // Snapshot identities include the timestamp/build number, not just the -SNAPSHOT version.
  jarComponent.set(upstreamJarArtifact.map { it.id.componentIdentifier.displayName })
  sbomComponent.set(upstreamSbomArtifact.map { it.id.componentIdentifier.displayName })
  outputFile.set(layout.buildDirectory.file("spdx/splunk-otel-javaagent.spdx.json"))
}
tasks.named("spdxSbom") {
  dependsOn(agentSbom)
}

// collect all instrumentation sub projects
project(":instrumentation").subprojects {
  val subProj = this
  plugins.withId("splunk.instrumentation-conventions") {
    javaagentDependencies.run {
      add(javaagentLibs.name, project(subProj.path))
    }
  }
}

tasks {
  jar {
    enabled = false
  }

  processResources {
    from(rootProject.file("licenses")) {
      into("META-INF/licenses")
    }
  }

  // building the final javaagent jar is done in 3 steps:

  // 1. all Splunk-specific javaagent libs are relocated (by the splunk.shadow-conventions plugin)
  val relocateJavaagentLibs = register<ShadowJar>("relocateJavaagentLibs") {
    configurations = listOf(javaagentLibs)

    duplicatesStrategy = DuplicatesStrategy.FAIL

    archiveFileName.set("javaagentLibs-relocated.jar")

    // exclude known bootstrap dependencies - they can't appear in the inst/ directory
    dependencies {
      exclude(dependency("org.slf4j:slf4j-api"))
      exclude(dependency("io.opentelemetry:opentelemetry-api"))
      exclude(dependency("io.opentelemetry:opentelemetry-common"))
      exclude(dependency("io.opentelemetry:opentelemetry-context"))
      exclude(dependency("io.opentelemetry.semconv:opentelemetry-semconv"))
      exclude(dependency("io.opentelemetry.semconv:opentelemetry-semconv-incubating"))
      // events API and metrics advice API
      exclude(dependency("io.opentelemetry:opentelemetry-api-incubator"))
    }

    exclude("META-INF/LICENSE")
    exclude("META-INF/LICENSE.txt")
    exclude("LICENSE.txt")
    exclude("THIRD_PARTY_LICENSES.txt")
    exclude("META-INF/maven/**")
    exclude("META-INF/versions/*/OSGI-INF/MANIFEST.MF")
  }

  // 2. the Splunk javaagent libs are then isolated - moved to the inst/ directory
  // having a separate task for isolating javaagent libs is required to avoid duplicates with the upstream javaagent
  // duplicatesStrategy in shadowJar won't be applied when adding files with with(CopySpec) because each CopySpec has
  // its own duplicatesStrategy
  val isolateJavaagentLibs = register<Copy>("isolateJavaagentLibs") {
    dependsOn(relocateJavaagentLibs)
    isolateClasses(relocateJavaagentLibs.get().outputs.files)

    into(layout.buildDirectory.dir("isolated/javaagentLibs"))
  }

  // 3. the relocated and isolated javaagent libs are merged together with the bootstrap libs (which undergo relocation
  // in this task) and the upstream javaagent jar; duplicates are removed
  shadowJar {
    configurations = listOf(bootstrapLibs, upstreamAgent)

    dependsOn(isolateJavaagentLibs)
    from(isolateJavaagentLibs.get().outputs)
    filesMatching("META-INF/licenses/licenses.md") {
      // rename our licenses report to avoid overwriting the one from upstream
      this.path = this.path.replace("licenses.md", "licenses-splunk-otel-java.md")
    }

    archiveClassifier.set("all")

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    mergeServiceFiles("inst/META-INF/services")
    // mergeServiceFiles requires that duplicate strategy is set to include
    filesMatching("inst/META-INF/services/**") {
      duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    // avoid warning about duplicate kotlin module files being silently dropped
    filesMatching("inst/META-INF/*.kotlin_module") {
      duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }

    manifest {
      attributes(
        mapOf(
          "Main-Class" to "io.opentelemetry.javaagent.OpenTelemetryAgent",
          "Agent-Class" to "com.splunk.opentelemetry.javaagent.SplunkAgent",
          "Premain-Class" to "com.splunk.opentelemetry.javaagent.SplunkAgent",
          "Can-Redefine-Classes" to true,
          "Can-Retransform-Classes" to true,
          "Implementation-Vendor" to "Splunk",
          "Implementation-Version" to "splunk-${project.version}-otel-$otelInstrumentationVersion",
        ),
      )
    }
  }

  // a separate task to create a no-classifier jar that's exactly the same as the -all one
  // because a no-classifier (main) jar is required by sonatype
  val mainShadowJar = register<Jar>("mainShadowJar") {
    archiveClassifier.set("")

    from(zipTree(shadowJar.get().archiveFile))

    manifest {
      attributes(shadowJar.get().manifest.attributes)
    }
  }

  assemble {
    dependsOn(shadowJar, mainShadowJar)
  }

  val t = this
  publishing {
    publications {
      register<MavenPublication>("maven") {
        artifactId = "splunk-otel-javaagent"
        groupId = "com.splunk"
        version = project.version.toString()

        artifact(mainShadowJar)
        artifact(t.named("sourcesJar"))
        artifact(t.named("javadocJar"))
        artifact(agentSbom.flatMap { it.outputFile }) {
          classifier = "spdx"
          extension = "json"
          builtBy(agentSbom)
        }

        pom {
          name.set("Splunk Distribution of OpenTelemetry Java")
          description.set("A distribution of the OpenTelemetry Instrumentation for Java project")
          url.set("https://github.com/signalfx/splunk-otel-java")
          packaging = "jar"

          licenses {
            license {
              name.set("The Apache License, Version 2.0")
              url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
          }

          developers {
            developer {
              id.set("splunk")
              name.set("Splunk Instrumentation Authors")
              email.set("support+java@signalfx.com")
              organization.set("Splunk")
              organizationUrl.set("https://www.splunk.com")
            }
          }

          scm {
            connection.set("https://github.com/signalfx/splunk-otel-java.git")
            developerConnection.set("https://github.com/signalfx/splunk-otel-java.git")
            url.set("https://github.com/signalfx/splunk-otel-java")
          }
        }
      }
    }
  }

  val gpgSecretKey = System.getenv("GPG_SECRET_KEY")
  val gpgPassword = System.getenv("GPG_PASSWORD")
  if (gpgSecretKey != null && gpgPassword != null) {
    signing {
      useInMemoryPgpKeys(gpgSecretKey, gpgPassword)
      sign(publishing.publications["maven"])
    }
  }

  val cleanLicenses = register<Delete>("cleanLicenses") {
    delete(rootProject.file("licenses"))
  }

  val generateLicenseReportEnabled = gradle.startParameter.taskNames.any { it.equals("generateLicenseReport") }
  named("generateLicenseReport").configure {
    dependsOn(cleanLicenses)
    // disable licence report generation unless this task is explicitly run
    // the files produced by this task are used by other tasks without declaring them as dependency
    // which gradle considers an error
    enabled = enabled && generateLicenseReportEnabled
  }
}

licenseReport {
  outputDir = rootProject.file("licenses").absolutePath

  renderers = arrayOf(InventoryMarkdownReportRenderer(
    "licenses.md",
    "splunk-otel-javaagent",
    File("$projectDir/license-overrides.txt")
  ))

  configurations = arrayOf(licenseReportDependencies.name)

  excludeBoms = true

  excludeGroups = arrayOf(
    "splunk-otel-java\\.instrumentation",
  )

  excludes = arrayOf(
    "io.opentelemetry:opentelemetry-bom-alpha",
  )

  filters = arrayOf(LicenseBundleNormalizer("$projectDir/license-normalizer-bundle.json", true))
}

fun CopySpec.isolateClasses(jars: Iterable<File>) {
  jars.forEach {
    from(zipTree(it)) {
      into("inst")
      rename("^(.*)\\.class\$", "\$1.classdata")
      exclude("META-INF/LICENSE")
      exclude("META-INF/INDEX.LIST")
      exclude("META-INF/*.DSA")
      exclude("META-INF/*.SF")
    }
  }
}
