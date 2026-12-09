package com.prismraw.camera;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Host JVM regression cases; does not need android.jar or a connected device. */
public final class CameraTopologyTest {
    private static Set<String> ids(String... values) {
        return new LinkedHashSet<>(Arrays.asList(values));
    }

    private static Map<String, Set<String>> topology(String... standalone) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String id : standalone) result.put(id, ids());
        return result;
    }

    private static void expectRoutes(Set<String> listed, Map<String, Set<String>> metadata, String... expected) {
        List<String> actual = new ArrayList<>();
        for (CameraTopology.Route route : CameraTopology.routes(listed, metadata)) {
            actual.add(route.id + "/" + route.owner + (route.listedOwner ? " public" : " fallback"));
        }
        if (!actual.equals(Arrays.asList(expected))) throw new AssertionError("Expected "
                + Arrays.toString(expected) + ", got " + actual);
    }

    public static void main(String[] args) {
        Map<String, Set<String>> xperia = topology("1", "2", "3", "4");
        xperia.put("0", ids("2", "3", "4"));
        expectRoutes(ids("0", "1", "2", "3", "4"), xperia,
                "0/0 public", "1/1 public", "2/2 public", "3/3 public", "4/4 public",
                "2/0 public", "3/0 public", "4/0 public");
        if (!CameraTopology.preferMain(true, 24, true, 23)
                || CameraTopology.preferMain(true, 60, true, 24)) {
            throw new AssertionError("The Xperia topology should prefer the 24 mm rear route");
        }

        Map<String, Set<String>> nubia = topology("0", "1", "2", "3");
        nubia.put("4", ids("0", "2", "3"));
        expectRoutes(ids("0", "1"), nubia, "0/0 public", "1/1 public", "2/2 fallback", "3/3 fallback",
                "0/4 fallback", "2/4 fallback", "3/4 fallback");
        if (CameraTopology.preferMain(false, 26, true, 35)
                || !CameraTopology.preferMain(true, 35, false, 26)) {
            throw new AssertionError("An unlisted auxiliary must not replace the 35 mm public rear route");
        }

        Map<String, Set<String>> sparse = topology("usb-camera", "7", "15");
        sparse.put("0", ids("0", "15", "aux-opaque"));
        expectRoutes(ids("0", "usb-camera"), sparse, "0/0 public", "usb-camera/usb-camera public",
                "15/0 public", "aux-opaque/0 public", "7/7 fallback", "15/15 fallback");
        if (!CameraTopology.preferMain(false, 35, false, 70)) {
            throw new AssertionError("A discovered rear camera must still be usable as default without a public rear route");
        }
        System.out.println("Camera topology: Xperia, Nubia, sparse IDs and main-lens ranking passed");
    }
}
