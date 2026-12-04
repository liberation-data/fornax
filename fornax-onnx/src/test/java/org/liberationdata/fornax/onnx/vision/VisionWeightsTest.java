package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

/** The vision models' catalogue entries: what kind each is, the parts its adapter opens, and every file pinned. */
class VisionWeightsTest {

    @Test
    void eachIsAPinnedCatalogueSetWithTheParts() {
        assertEquals(ModelSet.Kind.DETECTION, VisionWeights.GROUNDING_DINO_TINY.set().kind());
        assertEquals(ModelSet.Kind.SEGMENTATION, VisionWeights.SAM2_1_TINY.set().kind());
        assertEquals(ModelSet.Kind.SEGMENTATION, VisionWeights.SAM2_1_SMALL.set().kind());
        assertEquals(List.of("model", "tokenizer"), roles(VisionWeights.GROUNDING_DINO_TINY));
        for (var w : List.of(VisionWeights.SAM2_1_TINY, VisionWeights.SAM2_1_SMALL)) {
            assertEquals(List.of("encoder", "encoder data", "decoder", "decoder data"), roles(w));
        }
        for (var w : VisionWeights.values()) {
            assertEquals(ModelCatalog.ONNX_COMMUNITY_LICENSE, w.license());
            assertEquals("onnxruntime", w.set().engine());
            w.set().parts().forEach(p -> assertTrue(p.primary().pinned(), w + " " + p.role() + " isn't pinned"));
        }
    }

    static List<String> roles(VisionWeights w) {
        return w.set().parts().stream().map(ModelSet.Part::role).toList();
    }

    @Test
    void namedByIdOrName() {
        assertEquals(VisionWeights.SAM2_1_SMALL, VisionWeights.named("sam2.1-small"));
        assertEquals(VisionWeights.SAM2_1_SMALL, VisionWeights.named("SAM2_1_SMALL"));
        assertEquals(VisionWeights.GROUNDING_DINO_TINY, VisionWeights.named("grounding-dino-tiny"));
        assertEquals("Grounding DINO tiny", VisionWeights.GROUNDING_DINO_TINY.title());
        assertThrows(IllegalArgumentException.class, () -> VisionWeights.named("owlv2"));
    }

    @Test
    void aPartTheSetDoesntHaveIsRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> VisionWeights.SAM2_1_TINY.pinned("tokenizer"));
        assertEquals("sam2.1-tiny has no tokenizer", e.getMessage());
    }
}
