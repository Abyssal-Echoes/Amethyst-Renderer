package dev.voidclient.upscale.features;

import java.util.Set;

/** Extensions and features that are only of use together. */
public record FeatureSet(String name, Set<String> extensions, Set<VulkanFeature> features) {}
