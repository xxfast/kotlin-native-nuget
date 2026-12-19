package io.github.xxfast.kotlin.native.nuget.processor

import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import io.github.xxfast.kotlin.native.nuget.processor.cir.NugetContext
import io.github.xxfast.kotlin.native.nuget.processor.forward.ForwardBoundInterface
import io.github.xxfast.kotlin.native.nuget.processor.forward.PublishedScope
import io.github.xxfast.kotlin.native.nuget.processor.forward.parseBoundTypesManifest
import io.github.xxfast.kotlin.native.nuget.processor.forward.parsePublishedScopes
import io.github.xxfast.kotlin.native.nuget.processor.forward.parseWinRTNames
import java.io.File

public class NugetProcessorProvider : SymbolProcessorProvider {
  override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
    // ADR-088: the cross-pipeline manifest, written by `nugetGenerateBindings` (which
    // `kspKotlin{Target}` already dependsOn). Absent option or absent file means "nothing bound":
    // the option is only threaded when the project declares a `bind {}` dependency.
    val boundInterfaces: Map<String, ForwardBoundInterface> =
      environment.options["nuget.boundTypesManifest"]
        ?.takeIf { path -> path.isNotBlank() }
        ?.let(::File)
        ?.takeIf { file -> file.isFile }
        ?.let { file -> parseBoundTypesManifest(file.readText()) }
        .orEmpty()
        .associateBy { bound -> bound.kotlinName }

    // ADR-109: every OTHER forward publisher's export scope in this Gradle build, delivered as a
    // lazy `Provider<String>` KSP option (its body walks `rootProject.allprojects` after every
    // project is evaluated). Absent when this project does not publish, or when an older plugin
    // runs against this processor: then no duplicate-type warning can fire, as before.
    // Blank means absent, as for `nuget.boundTypesManifest`: an empty or blank namespace would
    // render a bare `namespace ` header and `global::.X` references.
    val rootNamespace: String = environment.options["nuget.namespace"]
      ?.takeIf { namespace -> namespace.isNotBlank() }
      ?: "Interop"
    val publishedScopes: List<PublishedScope> =
      parsePublishedScopes(environment.options["nuget.publishedScopes"], rootNamespace)

    val context = NugetContext(
      libraryName = environment.options["nuget.libraryName"] ?: "library",
      rootNamespace = rootNamespace,
      rootPackage = environment.options["nuget.rootPackage"] ?: "",
      className = environment.options["nuget.className"] ?: "NativeBindings",
      includePackages = environment.options["nuget.includePackages"]
        ?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
      excludePackages = environment.options["nuget.excludePackages"]
        ?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
      boundPackages = environment.options["nuget.boundPackages"]
        ?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
      // ADR-154: the additive dependency-admission entries. Absent option (an older plugin against
      // this processor) reads as empty, which is exactly the pre-ADR-154 behaviour.
      admit = environment.options["nuget.admit"]
        ?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
      // ADR-247: dependency callable roots. Absent option reads as empty (pre-ADR-247 behaviour).
      admitCallable = environment.options["nuget.admitCallable"]
        ?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
      // ADR-154 §6: anything but a literal "true" keeps the warn-and-skip default, so a missing or
      // malformed option can never fail a build that used to pass.
      strictDependencyTypes = environment.options["nuget.strictDependencyTypes"] == "true",
      boundInterfaces = boundInterfaces,
      publishedScopes = publishedScopes,
      // ADR-115 amendment: the markers this publisher waives. Trusted unvalidated: a name that
      // resolves to nothing simply waives nothing, and the SKIPPED_OPT_IN_MARKER warning beside it
      // prints the marker's real fully-qualified name.
      exportMarkers = environment.options["nuget.exportMarkers"]
        ?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet(),
      winrtSuperset = environment.options["nuget.winrtSuperset"] == "true",
      // ADR-245 decision 1: blank or absent means "no kotlin-winrt here". A named file that is not
      // there is the plugin's wiring failing, said loudly rather than read as an empty table. The
      // plugin passes a `file:` URI (KSP2 refuses whitespace in a provider's argument); a plain
      // path reads too.
      winrtNames = environment.options["nuget.winrtNames"]
        ?.takeIf { path -> path.isNotBlank() }
        ?.let { path -> if (path.startsWith("file:")) File(java.net.URI(path)) else File(path) }
        ?.let { file ->
          require(file.isFile) {
            "[nuget] The kotlin-winrt name table `$file` does not exist: run " +
              "nugetExtractWinRTNames before this KSP task."
          }
          parseWinRTNames(file.readText())
        },
      // ADR-246 decision 6: absent (an older plugin) or blank declares no projection, which is
      // what every module without `nuget { winrt { projection(...) } }` gets.
      winrtProjections = environment.options["nuget.winrtProjections"]
        ?.split(",")?.map(String::trim)?.filter { it.isNotEmpty() }?.toSet() ?: emptySet(),
    )

    return NugetProcessor(
      codeGenerator = environment.codeGenerator,
      logger = environment.logger,
      context = context,
    )
  }
}
