package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReadImageTest {

    private static JsonObject args(String path) {
        JsonObject a = new JsonObject();
        a.addProperty("path", path);
        return a;
    }

    @Test
    void imagesAreShownToModelsWithVision() throws Exception {
        Path dir = Files.createTempDirectory("read-image");
        Files.write(dir.resolve("shot.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        List<String> seen = new ArrayList<>();
        ToolContext ctx = new ToolContext(dir.toString(), null).withImages(true, seen::add);
        String result = new ReadTool().execute(args("shot.png"), ctx);
        assertTrue(result.startsWith("Image shot.png"), result);
        assertEquals(1, seen.size());
        assertEquals("data:image/png;base64,iVBORw==", seen.get(0));

        // The app's loader (which downsizes photos) wins over sending the file as is.
        seen.clear();
        ctx = new ToolContext(dir.toString(), null).withImages(true, seen::add).withImageLoader(f -> "data:image/jpeg;base64,x");
        new ReadTool().execute(args("shot.png"), ctx);
        assertEquals("data:image/jpeg;base64,x", seen.get(0));

        // Without image input the model is told it can't see it, instead of getting binary junk.
        seen.clear();
        ctx = new ToolContext(dir.toString(), null).withImages(false, seen::add);
        result = new ReadTool().execute(args("shot.png"), ctx);
        assertTrue(result.startsWith("Error:") && result.contains("no image input"), result);
        assertTrue(seen.isEmpty());
    }
}
