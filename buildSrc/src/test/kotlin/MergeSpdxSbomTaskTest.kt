import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MergeSpdxSbomTaskTest {
  @TempDir
  lateinit var directory: File

  private val mapper = ObjectMapper()
  private val version = "3.0.0-SNAPSHOT"
  private val snapshot = "io.opentelemetry.javaagent:opentelemetry-javaagent:$version:20261211.035115-67"
  private val upstreamName = "io.opentelemetry.javaagent:opentelemetry-javaagent"

  @Test
  fun `imports nested shaded dependencies and preserves the distribution root`() {
    val (local, supplier, jar) = inventories()
    val first = pkg("SPDXRef-first", "javaagent")
    val second = pkg("SPDXRef-second", "javaagent")
    val byteBuddy = pkg("SPDXRef-bytebuddy", "net.bytebuddy:byte-buddy-dep")
    supplier.withArray("packages").add(first).add(second).add(byteBuddy)
    supplier.withArray("relationships")
      .add(relationship("SPDXRef-root", "DEPENDS_ON", "SPDXRef-first"))
      .add(relationship("SPDXRef-first", "DEPENDS_ON", "SPDXRef-second"))
      .add(relationship("SPDXRef-second", "DEPENDS_ON", "SPDXRef-bytebuddy"))
    (supplier.path("packages")[0] as ObjectNode).put("sourceInfo", "git+https://github.com/open-telemetry/opentelemetry-java-instrumentation@abcdef")

    val result = merge(local, supplier, jar)

    assertEquals(5, result.path("packages").size())
    assertEquals(2, result.path("packages").count { it.path("name").asText() == "javaagent" })
    assertEquals("distribution", result.path("name").asText())
    assertEquals(local.path("documentNamespace"), result.path("documentNamespace"))
    assertEquals(
      listOf(relationship("SPDXRef-DOCUMENT", "DESCRIBES", "SPDXRef-root")),
      result.path("relationships").filter { it.path("relationshipType").asText() == "DESCRIBES" }
    )
    val firstId = dependencies(result, "SPDXRef-agent").single()
    val secondId = dependencies(result, firstId).single()
    val byteBuddyId = result.path("packages").single { it.path("name").asText() == "net.bytebuddy:byte-buddy-dep" }.path("SPDXID").asText()
    assertEquals(setOf(byteBuddyId), dependencies(result, secondId))
    assertTrue(result.path("packages").single { it.path("SPDXID").asText() == "SPDXRef-agent" }.path("sourceInfo").asText().contains("@abcdef"))
    assertTrue(result.path("comment").asText().contains(snapshot))
    assertTrue(result.path("comment").asText().contains(MergeSpdxSbomTask.sha256(jar)))
    assertClosedGraph(result)
  }

  @Test
  fun `deduplicates identical components but retains different versions and bytes`() {
    val (local, supplier, jar) = inventories()
    local.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a"))
    supplier.withArray("packages")
      .add(pkg("SPDXRef-same", "library", "1.0", "a", "?repository_url=https%3A%2F%2Frepo.maven.apache.org%2Fmaven2"))
      .add(pkg("SPDXRef-new-version", "library", "2.0", "b"))
      .add(pkg("SPDXRef-different-bytes", "library", "1.0", "c"))
    supplier.withArray("relationships").add(relationship("SPDXRef-root", "DEPENDS_ON", "SPDXRef-same"))
      .add(relationship("SPDXRef-same", "DEPENDS_ON", "SPDXRef-new-version"))

    val result = merge(local, supplier, jar)

    assertEquals(5, result.path("packages").size())
    assertEquals(1, result.path("packages").count {
      it.path("name").asText() == "library" && it.path("versionInfo").asText() == "1.0" &&
        it.path("checksums")[0].path("checksumValue").asText() == "a".repeat(64)
    })
    assertTrue(result.path("relationships").contains(relationship("SPDXRef-agent", "DEPENDS_ON", "SPDXRef-lib")))
    val newVersionId = result.path("packages").single { it.path("name").asText() == "library" && it.path("versionInfo").asText() == "2.0" }.path("SPDXID").asText()
    assertEquals(setOf(newVersionId), dependencies(result, "SPDXRef-lib"))
    assertClosedGraph(result)
  }

  @Test
  fun `renames colliding identifiers and document-scoped extracted licenses`() {
    val (local, supplier, jar) = inventories()
    local.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a").put("licenseDeclared", "LicenseRef-custom"))
    supplier.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a").put("licenseDeclared", "(LicenseRef-custom OR Apache-2.0)"))
    local.withArray("hasExtractedLicensingInfos").add(license("local license"))
    supplier.withArray("hasExtractedLicensingInfos").add(license("supplier license mentions LicenseRef-custom verbatim"))
    supplier.withArray("relationships").add(relationship("SPDXRef-root", "DEPENDS_ON", "SPDXRef-lib"))

    val result = merge(local, supplier, jar)

    val importedId = dependencies(result, "SPDXRef-agent").single()
    assertFalse(importedId == "SPDXRef-lib")
    val imported = result.path("packages").single { it.path("SPDXID").asText() == importedId }
    val supplierLicense = result.path("hasExtractedLicensingInfos").single { it.path("extractedText").asText().startsWith("supplier license") }
    val supplierLicenseId = supplierLicense.path("licenseId").asText()
    assertFalse(supplierLicenseId == "LicenseRef-custom")
    assertTrue(imported.path("licenseDeclared").asText().contains(supplierLicenseId))
    assertTrue(imported.path("licenseDeclared").asText().contains("Apache-2.0"))
    assertEquals(2, result.path("hasExtractedLicensingInfos").size())
    assertEquals("supplier license mentions LicenseRef-custom verbatim", supplierLicense.path("extractedText").asText())
    assertClosedGraph(result)
  }

  @Test
  fun `preserves external document references while renaming their local identifiers`() {
    val (local, supplier, jar) = inventories()
    fun externalDocument() = mapper.createObjectNode()
      .put("externalDocumentId", "DocumentRef-remote")
      .put("spdxDocument", "https://example.org/spdx/remote")
      .apply { putObject("checksum").put("algorithm", "SHA1").put("checksumValue", "a".repeat(40)) }
    local.withArray("externalDocumentRefs").add(externalDocument().put("spdxDocument", "https://example.org/spdx/other-remote"))
    supplier.withArray("externalDocumentRefs").add(externalDocument())
    supplier.withArray("relationships").add(relationship("SPDXRef-root", "DEPENDS_ON", "DocumentRef-remote:SPDXRef-lib"))
    supplier.withArray("packages").add(pkg("SPDXRef-lib", "SPDXRef-root"))

    val result = merge(local, supplier, jar)

    assertEquals(2, result.path("externalDocumentRefs").size())
    val target = dependencies(result, "SPDXRef-agent").single()
    assertEquals("SPDXRef-lib", target.substringAfter(':'))
    assertTrue(result.path("externalDocumentRefs").any { it.path("externalDocumentId").asText() == target.substringBefore(':') })
    val referencedDocument = result.path("externalDocumentRefs").single { it.path("externalDocumentId").asText() == target.substringBefore(':') }
    assertEquals("https://example.org/spdx/remote", referencedDocument.path("spdxDocument").asText())
    val externalIds = result.path("externalDocumentRefs").map { it.path("externalDocumentId").asText() }
    assertEquals(externalIds.size, externalIds.toSet().size)
    assertEquals(1, result.path("packages").count { it.path("name").asText() == "SPDXRef-root" })
  }

  @Test
  fun `does not deduplicate unrelated extracted licenses with matching names`() {
    val (local, supplier, jar) = inventories()
    local.withArray("packages").add(pkg("SPDXRef-local", "library", "1.0", "a").put("licenseDeclared", "LicenseRef-custom"))
    supplier.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a").put("licenseDeclared", "LicenseRef-custom"))
    local.withArray("hasExtractedLicensingInfos").add(license("local license"))
    supplier.withArray("hasExtractedLicensingInfos").add(license("supplier license"))

    assertEquals(4, merge(local, supplier, jar).path("packages").size())
  }

  @Test
  fun `retains differing license conclusions for identical artifacts`() {
    val (local, supplier, jar) = inventories()
    local.withArray("packages").add(pkg("SPDXRef-local", "library", "1.0", "a").put("licenseConcluded", "MIT"))
    supplier.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a").put("licenseConcluded", "Apache-2.0"))

    val result = merge(local, supplier, jar)

    assertEquals(setOf("MIT", "Apache-2.0"), result.path("packages")
      .filter { it.path("name").asText() == "library" }.map { it.path("licenseConcluded").asText() }.toSet())
  }

  @Test
  fun `does not conflate purl subpaths when ignoring repository qualifiers`() {
    val (local, supplier, jar) = inventories()
    local.withArray("packages").add(pkg("SPDXRef-local", "library", "1.0", "a", "?repository_url=https%3A%2F%2Frepo.example.org#first"))
    supplier.withArray("packages").add(pkg("SPDXRef-lib", "library", "1.0", "a", "?repository_url=https%3A%2F%2Frepo.example.org#second"))

    assertEquals(4, merge(local, supplier, jar).path("packages").size())
  }

  @Test
  fun `accepts documentDescribes as the upstream root representation`() {
    val (local, supplier, jar) = inventories()
    supplier.remove("relationships")
    supplier.putArray("documentDescribes").add("SPDXRef-root")

    assertEquals(2, merge(local, supplier, jar).path("packages").size())
  }

  @Test
  fun `rejects invalid packages outside the described dependency graph`() {
    val (local, supplier, jar) = inventories()
    supplier.withArray("packages").add(pkg("SPDXRef-unreachable", "library").apply { remove("downloadLocation") })

    val error = assertThrows(IllegalArgumentException::class.java) { merge(local, supplier, jar) }
    assertTrue(error.message!!.contains("download location"))
  }

  @Test
  fun `rejects unnamed packages`() {
    val (local, supplier, jar) = inventories()
    supplier.withArray("packages").add(pkg("SPDXRef-unnamed", "library").apply { remove("name") })

    val error = assertThrows(IllegalArgumentException::class.java) { merge(local, supplier, jar) }
    assertTrue(error.message!!.contains("name"))
  }

  @Test
  fun `rejects dangling dependencies`() {
    val (local, supplier, jar) = inventories()
    supplier.withArray("relationships").add(relationship("SPDXRef-root", "DEPENDS_ON", "SPDXRef-missing"))

    assertThrows(Exception::class.java) { merge(local, supplier, jar) }
  }

  @Test
  fun `copies files and snippet pointers when file identifiers collide`() {
    val (local, supplier, jar) = inventories()
    fun file(name: String) = mapper.createObjectNode().apply {
      put("SPDXID", "SPDXRef-file")
      put("fileName", name)
      putArray("checksums").add(mapper.createObjectNode().put("algorithm", "SHA1").put("checksumValue", "a".repeat(40)))
      put("licenseConcluded", "NOASSERTION")
      putArray("licenseInfoInFiles").add("Apache-2.0")
      put("copyrightText", "NOASSERTION")
    }
    local.withArray("files").add(file("local.java"))
    supplier.withArray("files").add(file("upstream.java"))
    supplier.withArray("snippets").add(mapper.createObjectNode().apply {
      put("SPDXID", "SPDXRef-snippet")
      put("snippetFromFile", "SPDXRef-file")
      put("licenseConcluded", "NOASSERTION")
      putArray("licenseInfoInSnippets").add("Apache-2.0")
      put("copyrightText", "NOASSERTION")
      putArray("ranges").add(mapper.createObjectNode().apply {
        putObject("startPointer").put("reference", "SPDXRef-file").put("offset", 0)
        putObject("endPointer").put("reference", "SPDXRef-file").put("offset", 10)
      })
    })

    val result = merge(local, supplier, jar)

    assertEquals(2, result.path("files").size())
    val importedFile = result.path("files").single { it.path("fileName").asText() == "upstream.java" }.path("SPDXID").asText()
    assertFalse(importedFile == "SPDXRef-file")
    val snippet = result.path("snippets").single()
    assertEquals(importedFile, snippet.path("snippetFromFile").asText())
    assertEquals(importedFile, snippet.path("ranges")[0].path("startPointer").path("reference").asText())
    assertEquals(importedFile, snippet.path("ranges")[0].path("endPointer").path("reference").asText())
    assertClosedGraph(result)
  }

  @Test
  fun `accepts matching release coordinates`() {
    val (local, supplier, jar) = inventories()
    local.path("packages").forEach { (it as ObjectNode).put("versionInfo", "2.34.0") }
    (supplier.path("packages")[0] as ObjectNode).put("versionInfo", "2.34.0")
    val release = "io.opentelemetry.javaagent:opentelemetry-javaagent:2.34.0"
    assertEquals(2, merge(local, supplier, jar, release, release).path("packages").size())
  }

  @Test
  fun `rejects different timestamped snapshots even with matching version labels`() {
    val (local, supplier, jar) = inventories()
    val error = assertThrows(IllegalArgumentException::class.java) {
      merge(local, supplier, jar, snapshot, snapshot.replace("-67", "-66"))
    }
    assertTrue(error.message!!.contains("same build"))
  }

  @Test
  fun `rejects an upstream inventory with a different version`() {
    val (local, supplier, jar) = inventories()
    (supplier.path("packages")[0] as ObjectNode).put("versionInfo", "2.34.0")
    val error = assertThrows(IllegalArgumentException::class.java) { merge(local, supplier, jar) }
    assertTrue(error.message!!.contains("version"))
  }

  @Test
  fun `rejects a local inventory for different jar bytes`() {
    val (local, supplier, jar) = inventories()
    jar.appendText("different artifact")
    val error = assertThrows(IllegalArgumentException::class.java) { merge(local, supplier, jar) }
    assertTrue(error.message!!.contains("SHA-256"))
  }

  @Test
  fun `rejects duplicate SPDX identifiers`() {
    val (local, supplier, jar) = inventories()
    supplier.withArray("packages").add(pkg("SPDXRef-root", "duplicate"))
    val error = assertThrows(IllegalArgumentException::class.java) { merge(local, supplier, jar) }
    assertTrue(error.message!!.contains("Duplicate SPDX"))
  }

  @Test
  fun `rejects a malformed supplier document`() {
    val (local, _, jar) = inventories()
    val localFile = File(directory, "local.json").apply { writeText(mapper.writeValueAsString(local)) }
    val supplierFile = File(directory, "supplier.json").apply { writeText("{\"spdxVersion\":\"SPDX-2.3\",\"spdxVersion\":\"SPDX-2.3\"}") }
    assertThrows(com.fasterxml.jackson.core.JsonProcessingException::class.java) {
      MergeSpdxSbomTask.merge(localFile, supplierFile, jar, snapshot, snapshot)
    }
  }

  private fun inventories(): Triple<ObjectNode, ObjectNode, File> {
    val jar = File(directory, "upstream.jar").apply { writeText("test upstream jar") }
    val local = document("distribution")
    local.withArray("packages").add(pkg("SPDXRef-root", "splunk-otel-javaagent"))
      .add(pkg("SPDXRef-agent", upstreamName, version).apply {
        withArray("checksums").add(mapper.createObjectNode().put("algorithm", "SHA256").put("checksumValue", MergeSpdxSbomTask.sha256(jar)))
      })
    local.withArray("relationships").add(relationship("SPDXRef-root", "DEPENDS_ON", "SPDXRef-agent"))
    val supplier = document("supplier")
    supplier.withArray("packages").add(pkg("SPDXRef-root", "javaagent", version))
    return Triple(local, supplier, jar)
  }

  private fun document(name: String): ObjectNode = mapper.createObjectNode().apply {
    put("spdxVersion", "SPDX-2.3")
    put("SPDXID", "SPDXRef-DOCUMENT")
    put("dataLicense", "CC0-1.0")
    put("name", name)
    put("documentNamespace", "https://example.org/spdx/$name")
    putObject("creationInfo").put("created", "2026-12-11T00:00:00Z").putArray("creators").add("Tool: test")
    putArray("packages")
    putArray("relationships").add(relationship("SPDXRef-DOCUMENT", "DESCRIBES", "SPDXRef-root"))
  }

  private fun pkg(id: String, name: String, version: String = "1.0", hash: String? = null, qualifiers: String = ""): ObjectNode = mapper.createObjectNode().apply {
    put("SPDXID", id)
    put("name", name)
    put("versionInfo", version)
    put("downloadLocation", "NOASSERTION")
    put("filesAnalyzed", false)
    put("licenseDeclared", "Apache-2.0")
    put("licenseConcluded", "NOASSERTION")
    put("copyrightText", "NOASSERTION")
    if (hash != null) {
      putArray("checksums").add(mapper.createObjectNode().put("algorithm", "SHA256").put("checksumValue", hash.repeat(64)))
      putArray("externalRefs").add(mapper.createObjectNode().put("referenceCategory", "PACKAGE-MANAGER")
        .put("referenceType", "purl").put("referenceLocator", "pkg:maven/test/$name@$version$qualifiers"))
    }
  }

  private fun license(text: String): ObjectNode = mapper.createObjectNode().put("licenseId", "LicenseRef-custom").put("extractedText", text)

  private fun relationship(from: String, type: String, to: String): ObjectNode = mapper.createObjectNode()
    .put("spdxElementId", from).put("relationshipType", type).put("relatedSpdxElement", to)

  private fun merge(local: ObjectNode, supplier: ObjectNode, jar: File, jarId: String = snapshot, sbomId: String = snapshot): ObjectNode {
    val localFile = File(directory, "local.json").apply { writeText(mapper.writeValueAsString(local)) }
    val supplierFile = File(directory, "supplier.json").apply { writeText(mapper.writeValueAsString(supplier)) }
    return MergeSpdxSbomTask.merge(localFile, supplierFile, jar, jarId, sbomId)
  }

  private fun assertClosedGraph(document: JsonNode) {
    val ids = document.findValues("SPDXID").map { it.asText() }
    assertEquals(ids.size, ids.toSet().size)
    document.path("relationships").forEach {
      assertTrue(it.path("spdxElementId").asText() in ids)
      assertTrue(it.path("relatedSpdxElement").asText() in ids)
    }
  }

  private fun dependencies(document: JsonNode, id: String): Set<String> = document.path("relationships")
    .filter { it.path("spdxElementId").asText() == id && it.path("relationshipType").asText() == "DEPENDS_ON" }
    .map { it.path("relatedSpdxElement").asText() }.toSet()
}
