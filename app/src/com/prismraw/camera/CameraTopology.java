package com.prismraw.camera;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Orders Camera2 routes by discovery source, without making any camera open requests. */
final class CameraTopology {
    // Camera2 assigns built-in cameras numeric IDs starting at zero. Probe a fixed window:
    // gaps are allowed and opaque public/physical IDs are still handled as reported.
    static final int BUILT_IN_PROBE_LIMIT = 16;

    static final class Route {
        final String id, owner;
        final boolean listedOwner;

        Route(String id, String owner, boolean listedOwner) {
            this.id = id;
            this.owner = owner;
            this.listedOwner = listedOwner;
        }
    }

    static List<Route> routes(Set<String> listed, Map<String, Set<String>> physicalByCamera) {
        List<Route> routes = new ArrayList<>();
        for (String id : listed) routes.add(new Route(id, id, true));
        for (String owner : listed) addPhysical(routes, owner, physicalByCamera.get(owner), true);

        // An unlisted logical camera can provide a backup route to its children; do not
        // present the wrapper as another lens. A standalone numeric ID is a direct candidate.
        for (Map.Entry<String, Set<String>> camera : physicalByCamera.entrySet()) {
            String id = camera.getKey();
            if (!listed.contains(id) && camera.getValue().isEmpty()) routes.add(new Route(id, id, false));
        }
        for (Map.Entry<String, Set<String>> camera : physicalByCamera.entrySet()) {
            if (!listed.contains(camera.getKey())) addPhysical(routes, camera.getKey(), camera.getValue(), false);
        }
        return routes;
    }

    private static void addPhysical(List<Route> routes, String owner, Set<String> physical, boolean listed) {
        if (physical == null) return;
        for (String id : physical) if (!owner.equals(id)) routes.add(new Route(id, owner, listed));
    }

    static boolean preferMain(boolean listed, float equivalent, boolean currentListed, float currentEquivalent) {
        // Auxiliary discovery must not displace a rear camera reachable by a public route.
        if (listed != currentListed) return listed;
        return mainDistance(equivalent) < mainDistance(currentEquivalent);
    }

    private static double mainDistance(float equivalent) {
        return equivalent > 0 ? Math.abs(Math.log(equivalent / 26.0)) : Double.POSITIVE_INFINITY;
    }
}
