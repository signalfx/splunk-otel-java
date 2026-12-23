import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.spdx.core.CoreModelObject
import org.spdx.jacksonstore.MultiFormatStore
import org.spdx.library.ModelCopyManager
import org.spdx.library.SpdxModelFactory
import org.spdx.library.model.v2.SpdxConstantsCompatV2
import org.spdx.library.model.v2.SpdxDocument
import org.spdx.library.model.v2.SpdxPackage
import org.spdx.storage.simple.InMemSpdxStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** Composes supplier inventory with the distribution's own resolved dependency graph. */
abstract class MergeSpdxSbomTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val distributionSbom: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val supplierSbom: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val supplierJar: RegularFileProperty

  @get:Input
  abstract val jarComponent: Property<String>

  @get:Input
  abstract val sbomComponent: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun generate() {
    val result = merge(
      distributionSbom.get().asFile,
      supplierSbom.get().asFile,
      supplierJar.get().asFile,
      jarComponent.get(),
      sbomComponent.get()
    )
    outputFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n")
    }
  }

  companion object {
    private const val UPSTREAM_NAME = "io.opentelemetry.javaagent:opentelemetry-javaagent"
    private val mapper = ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    internal fun merge(
      localFile: File,
      supplierFile: File,
      jar: File,
      jarIdentity: String,
      sbomIdentity: String
    ): ObjectNode {
      require(jarIdentity == sbomIdentity) {
        "Upstream JAR and SBOM must resolve to the same build: $jarIdentity != $sbomIdentity"
      }
      val target = read(localFile)
      val source = read(supplierFile)
      val local = target.json
      val supplier = source.json
      val localPackages = local.withArray("packages")
      val upstream = requireNotNull(localPackages.singleOrNull { it.path("name").asText() == UPSTREAM_NAME }) {
        "Expected one $UPSTREAM_NAME package in ${localFile.name}"
      }
      val rootId = requireNotNull(source.document.documentDescribes.singleOrNull()?.id) {
        "Expected one described upstream agent package in ${supplierFile.name}"
      }
      val supplierRoot = requireNotNull(supplier.path("packages").singleOrNull { it.path("SPDXID").asText() == rootId }) {
        "Upstream document must describe an agent package"
      }
      require(supplierRoot.path("versionInfo") == upstream.path("versionInfo")) {
        "Upstream SBOM version ${supplierRoot.path("versionInfo").asText()} does not match agent ${upstream.path("versionInfo").asText()}"
      }
      val jarHash = sha256(jar)
      require(upstream.path("checksums").any {
        it.path("algorithm").asText() == "SHA256" && it.path("checksumValue").asText().equals(jarHash, true)
      }) { "Distribution SBOM does not describe the resolved upstream JAR's SHA-256" }

      val targetStore = target.store
      val sourceStore = source.store
      val targetNamespace = target.document.documentUri
      val sourceDocument = source.document
      val sourceNamespace = sourceDocument.documentUri
      val copyManager = ModelCopyManager()
      // Keep Splunk's document root, and attach upstream dependencies to its prebuilt agent package.
      val reusedPackages = mutableMapOf(rootId to upstream.path("SPDXID").asText())
      // Reuse only byte-identical Maven components with matching metadata.
      // Project names alone are not identities (upstream has many projects named "javaagent").
      for (pkg in supplier.path("packages")) {
        val id = pkg.path("SPDXID").asText()
        if (id == rootId) continue
        val existing = localPackages.firstOrNull { sameArtifact(it, pkg) }
        if (existing != null) {
          reusedPackages[id] = existing.path("SPDXID").asText()
        }
      }
      reusedPackages.forEach { (sourceId, targetId) ->
        copyManager.putCopiedId(sourceStore, "$sourceNamespace#$sourceId", targetStore, "$targetNamespace#$targetId")
      }
      val targetDocument = SpdxDocument(targetStore, targetNamespace, copyManager, false)
      targetDocument.externalDocumentRefs.addAll(sourceDocument.externalDocumentRefs)
      targetDocument.extractedLicenseInfos.addAll(sourceDocument.extractedLicenseInfos)
      // Copy every named item, including components not reachable from the described package.
      // ModelCopyManager handles object graphs, license expressions, and identifier collisions.
      sourceStore.getAllItems("$sourceNamespace#", null).use { items ->
        items.filter { it.objectUri != sourceDocument.objectUri }.sorted(compareBy { it.objectUri }).forEach {
          copyManager.copy(targetStore, sourceStore, it.objectUri, "SPDX-2.3", "$targetNamespace#")
        }
      }
      reusedPackages.forEach { (sourceId, targetId) ->
        val targetPackage = SpdxPackage(targetStore, targetNamespace, targetId, copyManager, false)
        val sourcePackage = SpdxPackage(sourceStore, sourceNamespace, sourceId, copyManager, false)
        targetPackage.relationships.addAll(sourcePackage.relationships)
      }
      // URI remapping must also update the redundant SPDX 2 ID properties used by the JSON store.
      targetDocument.extractedLicenseInfos.forEach {
        targetStore.setValue(it.objectUri, SpdxConstantsCompatV2.PROP_LICENSE_ID, it.id)
      }
      targetDocument.externalDocumentRefs.forEach {
        targetStore.setValue(it.objectUri, SpdxConstantsCompatV2.PROP_EXTERNAL_DOCUMENT_ID, it.id)
      }
      val provenance = "Includes upstream inventory ${supplier.path("documentNamespace").asText()} " +
        "(SHA-256 ${sha256(supplierFile)}) for $jarIdentity (JAR SHA-256 $jarHash). " +
        "Shaded and relocated code is attributed to its original components. " +
        "Supplier inventory is retained; assembly can exclude duplicate classes."
      targetDocument.setComment(listOf(local.path("comment").asText(), provenance).filter { it.isNotEmpty() }.joinToString("\n"))
      if (supplierRoot.has("sourceInfo")) {
        SpdxPackage(targetStore, targetNamespace, upstream.path("SPDXID").asText(), copyManager, false)
          .setSourceInfo(listOf(upstream.path("sourceInfo").asText(), supplierRoot.path("sourceInfo").asText())
            .filter { it.isNotEmpty() }.joinToString("\n"))
      }
      val merged = ByteArrayOutputStream().use { output ->
        targetStore.serialize(output, targetDocument)
        mapper.readTree(output.toByteArray()) as ObjectNode
      }
      parse(merged, "composed SBOM")
      return merged
    }

    private fun sameArtifact(a: JsonNode, b: JsonNode): Boolean {
      fun purl(pkg: JsonNode) = pkg.path("externalRefs").singleOrNull {
        it.path("referenceType").asText() == "purl"
      }?.path("referenceLocator")?.asText()?.let { value ->
        val fragment = value.substringAfter('#', "")
        val parts = value.substringBefore('#').split('?', limit = 2)
        val qualifiers = parts.getOrNull(1)?.split('&')?.filterNot { it.startsWith("repository_url=") }?.sorted().orEmpty()
        parts[0] + (if (qualifiers.isEmpty()) "" else "?${qualifiers.joinToString("&")}") +
          (if (fragment.isEmpty()) "" else "#$fragment")
      }
      val identity = purl(a) ?: return false
      if (identity != purl(b)) return false
      fun metadata(pkg: JsonNode) = pkg.deepCopy<ObjectNode>().apply {
        remove(listOf("SPDXID", "checksums", "downloadLocation", "externalRefs"))
      }
      val details = metadata(a)
      if (details != metadata(b)) return false
      // LicenseRef values are document-scoped, including in conclusions and file-license lists.
      if (details.toString().contains("LicenseRef-")) return false
      fun otherReferences(pkg: JsonNode) = pkg.path("externalRefs").filter { it.path("referenceType").asText() != "purl" }.toSet()
      if (otherReferences(a) != otherReferences(b)) return false
      fun hashes(pkg: JsonNode) = pkg.path("checksums").associate {
        it.path("algorithm").asText() to it.path("checksumValue").asText().lowercase()
      }
      val left = hashes(a)
      val right = hashes(b)
      val common = left.keys.intersect(right.keys)
      return "SHA256" in common && common.all { left[it] == right[it] }
    }

    private class Inventory(val json: ObjectNode, val store: MultiFormatStore, val document: SpdxDocument)

    private fun read(file: File): Inventory {
      require(file.length() <= 32 * 1024 * 1024) { "SBOM exceeds 32 MiB: ${file.name}" }
      val document = mapper.readTree(file) as? ObjectNode ?: error("Expected an SPDX JSON object")
      return parse(document, file.name)
    }

    private fun parse(document: ObjectNode, label: String): Inventory {
      require(document.path("spdxVersion").asText() == "SPDX-2.3") { "Only SPDX 2.3 inventories can be composed" }
      val ids = document.findValues("SPDXID").map { it.asText() }
      require(ids.size == ids.toSet().size) { "Duplicate SPDX identifiers in $label" }
      // The model verifier does not enforce the required package name field.
      require(document.path("packages").all { it.path("name").isTextual && it.path("name").asText().isNotBlank() }) {
        "Every package must have a name in $label"
      }
      SpdxModelFactory.init()
      val store = MultiFormatStore(InMemSpdxStore(), MultiFormatStore.Format.JSON)
      val model = mapper.writeValueAsBytes(document).inputStream().use { store.deSerialize(it, false) }
      // Document.verify() follows relationships; also check unreferenced packages/files/snippets.
      val errors = SpdxModelFactory.getSpdxObjects(store, null, null, "${model.documentUri}#", null).use { objects ->
        objects.map { it as CoreModelObject }.flatMap { it.verify().stream() }.distinct().toList()
      }
      require(errors.isEmpty()) { "Invalid SPDX inventory in $label: ${errors.joinToString()}" }
      return Inventory(document, store, model)
    }

    internal fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        var count = input.read(buffer)
        while (count != -1) {
          digest.update(buffer, 0, count)
          count = input.read(buffer)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }
  }
}
