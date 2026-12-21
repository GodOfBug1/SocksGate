package com.socksgate.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitTunnelAndReorderTest {
  @Test
  fun resolveVpnAppFilterHandlesAllModes() {
    val self = "com.socksgate"

    // OFF: all apps except self
    val off = resolveVpnAppFilter(
      SplitTunnelSettings(mode = SplitTunnelMode.OFF, selectedPackages = setOf("com.example.a")),
      self,
    )
    assertTrue(off.allowedPackages.isEmpty())
    assertEquals(listOf(self), off.disallowedPackages)

    // EXCLUDE: always includes self plus selected packages
    val exclude = resolveVpnAppFilter(
      SplitTunnelSettings(mode = SplitTunnelMode.EXCLUDE, selectedPackages = setOf("com.b", "com.a")),
      self,
    )
    assertTrue(exclude.allowedPackages.isEmpty())
    assertEquals(listOf("com.a", "com.b", self), exclude.disallowedPackages)

    // INCLUDE: excludes self from allowed list
    val include = resolveVpnAppFilter(
      SplitTunnelSettings(mode = SplitTunnelMode.INCLUDE, selectedPackages = setOf("com.z", self, "com.m")),
      self,
    )
    assertEquals(listOf("com.m", "com.z"), include.allowedPackages)
    assertTrue(include.disallowedPackages.isEmpty())

    // INCLUDE with empty selection falls back to disallowing self only
    val includeEmpty = resolveVpnAppFilter(
      SplitTunnelSettings(mode = SplitTunnelMode.INCLUDE, selectedPackages = emptySet()),
      self,
    )
    assertTrue(includeEmpty.allowedPackages.isEmpty())
    assertEquals(listOf(self), includeEmpty.disallowedPackages)

    // INCLUDE containing only self also falls back safely
    val includeOnlySelf = resolveVpnAppFilter(
      SplitTunnelSettings(mode = SplitTunnelMode.INCLUDE, selectedPackages = setOf(self)),
      self,
    )
    assertTrue(includeOnlySelf.allowedPackages.isEmpty())
    assertEquals(listOf(self), includeOnlySelf.disallowedPackages)
  }

  @Test
  fun splitTunnelModeFromIdDefaultsToOff() {
    assertEquals(SplitTunnelMode.OFF, SplitTunnelMode.fromId(null))
    assertEquals(SplitTunnelMode.OFF, SplitTunnelMode.fromId("unknown"))
    assertEquals(SplitTunnelMode.INCLUDE, SplitTunnelMode.fromId("include"))
    assertEquals(SplitTunnelMode.EXCLUDE, SplitTunnelMode.fromId("EXCLUDE"))
  }

  @Test
  fun listMovedReordersSafely() {
    val items = listOf("a", "b", "c", "d")
    assertEquals(listOf("b", "c", "a", "d"), items.moved(0, 2))
    assertEquals(listOf("a", "d", "b", "c"), items.moved(3, 1))
    assertEquals(items, items.moved(1, 1))
    assertEquals(items, items.moved(-1, 2))
    assertEquals(items, items.moved(1, 10))
  }
}
