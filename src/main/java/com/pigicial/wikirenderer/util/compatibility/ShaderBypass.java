package com.pigicial.wikirenderer.util.compatibility;

import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.vertices.ImmediateState;

/**
 * Stops Iris from swapping its shader pack programs into WikiRenderer's own drawing.
 * <p>
 * Renders are drawn into their own framebuffers with vanilla programs. Shader pack programs instead write into
 * Iris's buffers, which left area renders empty or broken while a pack was on.
 */
public class ShaderBypass {
    private static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");

    private static int depth = 0;
    private static boolean previousBypass;
    private static boolean previousRenderingLevel;

    public static void begin() {
        if (!IRIS_LOADED || depth++ > 0) return;

        try {
            previousBypass = ImmediateState.bypass;
            previousRenderingLevel = ImmediateState.isRenderingLevel;
            ImmediateState.bypass = true;
            ImmediateState.isRenderingLevel = false;
        } catch (LinkageError ignored) {
        }
    }

    public static void end() {
        if (!IRIS_LOADED || --depth > 0) return;

        try {
            ImmediateState.bypass = previousBypass;
            ImmediateState.isRenderingLevel = previousRenderingLevel;
        } catch (LinkageError ignored) {
        }
    }
}
