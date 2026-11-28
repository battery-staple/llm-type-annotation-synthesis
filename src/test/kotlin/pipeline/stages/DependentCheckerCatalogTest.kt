package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.FreedomPolicy
import pipeline.config.SynthesisSection

/** The dependent-checker catalog entries are real and policy-gated at use sites. */
class DependentCheckerCatalogTest {

    private fun policy(ceiling: FreedomLevel, overrides: Map<String, String> = emptyMap()) =
        EffectiveFreedomPolicy(
            ceiling,
            overrides.mapValues { (id, raw) -> FeatureCatalog.parseLevel(id, raw) },
        )

    @Test
    fun `value checker is a supported built-in with IntRange and MinLen`() {
        val value = BuiltinCheckerCatalog.require("org.checkerframework.common.value.ValueChecker")
        assertEquals("Value Checker", value.displayName)
        assertEquals("org.checkerframework.common.value.qual", value.importPrefix)
        assertTrue(
            value.qualifierNames.containsAll(
                listOf(
                    "org.checkerframework.common.value.qual.IntRange",
                    "org.checkerframework.common.value.qual.MinLen",
                )
            )
        )
        assertTrue(BuiltinCheckerCatalog.supportedProcessors.contains(value.processor))
    }

    @Test
    fun `every catalog dependent qualifier is policy gated at its use site`() {
        val catalogDependent = setOf(
            "org.checkerframework.common.value.qual.IntRange",
            "org.checkerframework.common.value.qual.MinLen",
            "org.checkerframework.checker.regex.qual.Regex",
            "org.checkerframework.checker.nullness.qual.KeyFor",
        )
        assertEquals(catalogDependent, BuiltinCheckerCatalog.dependentQualifierFeature.keys)

        val l0 = policy(FreedomLevel.LEVEL_0)
        val l2 = policy(FreedomLevel.LEVEL_2)
        assertEquals(emptySet<String>(), BuiltinCheckerCatalog.enabledDependentQualifierNames(l0))
        assertEquals(catalogDependent, BuiltinCheckerCatalog.enabledDependentQualifierNames(l2))

        val advertised = BuiltinCheckerCatalog.visibleQualifierNames(catalogDependent.toList(), l2).toSet()
        assertEquals(catalogDependent, advertised)
        assertTrue(
            BuiltinCheckerCatalog.visibleQualifierNames(catalogDependent.toList(), l0).isEmpty(),
            "no dependent qualifier may be advertised at L0"
        )
    }

    @Test
    fun `visibility of dependent names follows policy not catalog mutation`() {
        val base = BuiltinCheckerCatalog.value.qualifierNames
        val l0 = policy(FreedomLevel.LEVEL_0)
        val l2 = policy(FreedomLevel.LEVEL_2)

        assertFalse(BuiltinCheckerCatalog.enabledDependentQualifierNames(l0).contains(
            "org.checkerframework.common.value.qual.IntRange"
        ))
        assertTrue(BuiltinCheckerCatalog.enabledDependentQualifierNames(l2).contains(
            "org.checkerframework.common.value.qual.IntRange"
        ))

        val l0Names = BuiltinCheckerCatalog.visibleQualifierNames(base, l0)
        assertFalse(l0Names.contains("org.checkerframework.common.value.qual.IntRange"))
        assertFalse(l0Names.contains("org.checkerframework.checker.nullness.qual.KeyFor"))

        val l2Names = BuiltinCheckerCatalog.visibleQualifierNames(base, l2)
        assertTrue(l2Names.contains("org.checkerframework.common.value.qual.IntRange"))
        assertTrue(l2Names.contains("org.checkerframework.common.value.qual.MinLen"))
        assertTrue(l2Names.contains("org.checkerframework.checker.nullness.qual.KeyFor"))
        assertTrue(l2Names.contains("org.checkerframework.checker.regex.qual.Regex"))
    }

    @Test
    fun `contract names follow policy`() {
        val l0 = policy(FreedomLevel.LEVEL_0)
        val l1 = policy(FreedomLevel.LEVEL_1)

        assertFalse(BuiltinCheckerCatalog.enabledContractAnnotationNames(l0).contains(
            "org.checkerframework.framework.qual.RequiresQualifier"
        ))
        assertTrue(BuiltinCheckerCatalog.enabledContractAnnotationNames(l1).contains(
            "org.checkerframework.framework.qual.RequiresQualifier"
        ))
        assertTrue(BuiltinCheckerCatalog.enabledContractAnnotationNames(l1).contains(
            "org.checkerframework.framework.qual.EnsuresQualifierIf"
        ))
    }

    @Test
    fun `config-only feature move is reflected in dependent name sets`() {
        val default = FreedomPolicy.from(SynthesisSection(freedomLevel = FreedomLevel.LEVEL_0))
        val lifted = FreedomPolicy.from(
            SynthesisSection(
                freedomLevel = FreedomLevel.LEVEL_0,
                featureLevels = mapOf("value_range_qualifiers" to "level0"),
            )
        )
        assertFalse(BuiltinCheckerCatalog.enabledDependentQualifierNames(default).contains(
            "org.checkerframework.common.value.qual.MinLen"
        ))
        assertTrue(BuiltinCheckerCatalog.enabledDependentQualifierNames(lifted).contains(
            "org.checkerframework.common.value.qual.MinLen"
        ))
    }
}
