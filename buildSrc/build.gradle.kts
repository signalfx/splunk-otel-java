plugins {
  `kotlin-dsl`

  // When updating, update below in dependencies too
  id("com.diffplug.spotless") version "8.12.0"
}

spotless {
  kotlinGradle {
    ktlint().editorConfigOverride(
      mapOf(
        "indent_size" to "2",
        "continuation_indent_size" to "2",
        "max_line_length" to "160",
        "insert_final_newline" to "true",
        "ktlint_standard_no-wildcard-imports" to "disabled",
        // ktlint does not break up long lines, it just fails on them
        "ktlint_standard_max-line-length" to "disabled",
        // ktlint makes it *very* hard to locate where this actually happened
        "ktlint_standard_trailing-comma-on-call-site" to "disabled",
        // depends on ktlint_standard_wrapping
        "ktlint_standard_trailing-comma-on-declaration-site" to "disabled",
        // also very hard to find out where this happens
        "ktlint_standard_wrapping" to "disabled"
      )
    )
    target("**/*.gradle.kts")
  }
}

repositories {
  val artifactoryUrl = System.getenv("MAVEN_REPOSITORY_URL")
  if (artifactoryUrl != null) {
    maven {
      name = "artifactory"
      url = uri(artifactoryUrl)
      credentials(PasswordCredentials::class)
    }
  } else {
    gradlePluginPortal()
  }

  // for otel upstream snapshots
  maven {
    url = uri("https://central.sonatype.com/repository/maven-snapshots/")
  }
}

dependencies {
  implementation(gradleApi())

  implementation("com.diffplug.spotless:spotless-plugin-gradle:8.12.0")
  implementation("io.opentelemetry.instrumentation:gradle-plugins:2.33.0-alpha")
  implementation("org.spdx:spdx-gradle-plugin:0.12.0")
  // Keep aligned with the SPDX plugin's runtime dependencies.
  implementation("org.spdx:spdx-jackson-store:2.0.6")
  implementation("org.spdx:java-spdx-library:2.0.4")
  testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")

  // keep these versions in sync with settings.gradle.kts
  implementation("com.gradleup.shadow:shadow-gradle-plugin:9.6.1") {
    // SPDX uses the Maven 3 resolver; newer Plexus versions require the Maven 4 API.
    exclude("org.codehaus.plexus", "plexus-utils")
    exclude("org.codehaus.plexus", "plexus-xml")
  }
}

tasks.test {
  useJUnitPlatform()
}
