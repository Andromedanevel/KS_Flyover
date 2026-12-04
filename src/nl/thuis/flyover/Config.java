// SPDX-License-Identifier: Apache-2.0
package nl.thuis.flyover;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** The plugin's settings, validated once per configure. Immutable. */
final class Config {
    private static final Pattern ENTITY_ID = Pattern.compile("[a-z0-9_]+\\.[a-z0-9_]+");

    final String flightsEntity;
    final int maxDistanceKm;
    final int maxPlanes;
    final int heightPercent;
    final int sizeDp;
    final int crossingSeconds;
    final int pauseSeconds;
    final boolean showLabel;
    final boolean showTrail;
    final boolean nightLights;
    final int fps;
    final List<String> views;
    final int labelStyle;
    final boolean typeShapes;
    final String issEntity;
    final int issMinElevation;

    static final int LABEL_FLIGHT = 0, LABEL_CODES = 1, LABEL_CITIES = 2, LABEL_FLIGHT_ROUTE = 3;
    static final String[] LABEL_OPTIONS = {"Flight number and type", "Airport codes", "Cities", "Flight number and airport codes"};

    Config(Map<String, Object> s) {
        String entity = string(s, "flightsEntity", "sensor.flightradar24_current_in_area").trim();
        flightsEntity = ENTITY_ID.matcher(entity).matches() ? entity : "";
        maxDistanceKm = number(s, "maxDistance", 15, 1, 100);
        maxPlanes = number(s, "maxPlanes", 2, 1, 2);
        heightPercent = number(s, "height", 28, 5, 85);
        sizeDp = number(s, "size", 64, 24, 160);
        crossingSeconds = number(s, "crossing", 40, 10, 180);
        pauseSeconds = number(s, "pause", 15, 0, 300);
        showLabel = bool(s, "showLabel", true);
        showTrail = bool(s, "showTrail", true);
        nightLights = bool(s, "nightLights", true);
        fps = number(s, "fps", 60, 10, 60);
        List<String> list = new ArrayList<>();
        for (String part : string(s, "views", "").split(",")) {
            String v = part.trim().toLowerCase(Locale.ROOT);
            if (!v.isEmpty()) list.add(v);
        }
        views = Collections.unmodifiableList(list);
        String style = string(s, "labelStyle", LABEL_OPTIONS[0]);
        int found = 0;
        for (int i = 0; i < LABEL_OPTIONS.length; i++) if (LABEL_OPTIONS[i].equals(style)) found = i;
        labelStyle = found;
        typeShapes = bool(s, "typeShapes", true);
        String iss = string(s, "issEntity", "sensor.iss").trim();
        issEntity = ENTITY_ID.matcher(iss).matches() ? iss : "";
        issMinElevation = number(s, "issMinElevation", 10, 0, 80);
    }

    /** One full cycle of a plane: across the screen, then the pause before it comes round again. */
    long cycleMs() { return (crossingSeconds + pauseSeconds) * 1000L; }

    /** Crossing time for one shape: helicopters and light aircraft cross more slowly when shapes match the type. */
    long crossingMs(Shapes.Shape shape) {
        return (long) (crossingSeconds * 1000L * (typeShapes ? shape.slowness : 1f));
    }

    /** The longest cycle any shape can have; a plane that left the area is kept this long to finish its pass. */
    long longestCycleMs() { return (long) (crossingSeconds * 1000L * Shapes.MAX_SLOWNESS) + pauseSeconds * 1000L; }

    /**
     * The strip of screen the flight paths use, as {top, height} in dp, for a kiosk this many dp tall. The overlay
     * covers only this strip: KS copies every overlay frame in full, so a strip is far cheaper than the whole screen.
     * It holds the ISS lane, both plane lanes, the slight climb, the largest silhouette and the label, with a margin.
     */
    int[] band(float screenHeightDp) {
        float baseH = sizeDp * Shapes.H / Shapes.W;
        float laneTop = screenHeightDp * heightPercent / 100f;
        float issTop = Math.max(screenHeightDp * 0.04f, laneTop - baseH * 2.4f);
        float top = Math.max(0f, Math.min(issTop, laneTop) - screenHeightDp * 0.04f - baseH - 12f);
        float bottom = Math.min(screenHeightDp, laneTop + baseH * 2.4f + baseH * 2.4f + 12f);
        int t = (int) Math.floor(top);
        return new int[] {t, Math.max(1, (int) Math.ceil(bottom) - t)};
    }

    /** Whether the HA template needs to be subscribed again for this change. */
    boolean sameQuery(Config other) {
        return other != null && flightsEntity.equals(other.flightsEntity)
            && maxDistanceKm == other.maxDistanceKm && maxPlanes == other.maxPlanes
            && issEntity.equals(other.issEntity) && issMinElevation == other.issMinElevation;
    }

    /**
     * The template Home Assistant renders and streams back. It does the filtering on the HA side, so the plugin never
     * has to receive the full Flightradar24 attribute (which can be larger than the 30 KB KS passes on). Result:
     * v1|d or n|id,flight,type,heading,from,to,fromCity,toCity,category|... Commas and bars inside values become spaces.
     */
    String template() {
        return "{%- set ns = namespace(out=[]) -%}"
            + "{%- set fl = state_attr('" + flightsEntity + "', 'flights') -%}"
            + "{%- if fl is iterable and fl is not string -%}"
            + "{%- for f in fl | selectattr('distance', 'number') | sort(attribute='distance') -%}"
            + "{%- if ns.out | length < " + maxPlanes + " and f.distance <= " + maxDistanceKm
            + " and (f.on_ground | default(0) | int(0)) == 0 -%}"
            + "{%- set ns.out = ns.out + [[(f.id or '') | string, f.flight_number or f.callsign or '',"
            + " f.aircraft_code or '', (f.heading or 0) | int(0),"
            + " f.airport_origin_code_iata or '', f.airport_destination_code_iata or '',"
            + " f.airport_origin_city or '', f.airport_destination_city or '', f.aircraft_category or '']"
            + " | map('string') | map('replace', ',', ' ') | map('replace', '|', ' ') | join(',')] -%}"
            + "{%- endif -%}{%- endfor -%}{%- endif -%}"
            + issTemplate()
            + "v1|{{ 'n' if is_state('sun.sun', 'below_horizon') else 'd' }}|{{ ns.out | join('|') }}";
    }

    /**
     * Adds "@iss,elevation,peopleInSpace" while the ISS is above the minimum elevation. HA's ISS integration gives the
     * station's position (lat/long, or latitude/longitude with "Show on map"); its elevation above our horizon follows
     * from the ground distance and an orbit of about 420 km.
     */
    private String issTemplate() {
        if (issEntity.isEmpty()) return "";
        String e = "'" + issEntity + "'";
        return "{%- set la = (state_attr(" + e + ", 'latitude') or state_attr(" + e + ", 'lat')) | float(none) -%}"
            + "{%- set lo = (state_attr(" + e + ", 'longitude') or state_attr(" + e + ", 'long')) | float(none) -%}"
            + "{%- if la is not none and lo is not none -%}"
            + "{%- set th = distance(state_attr('zone.home', 'latitude'), state_attr('zone.home', 'longitude'), la, lo)"
            + " / 6371.0 -%}"
            + "{%- set el = (atan2(cos(th) - 6371.0 / 6791.0, sin(th)) * 180 / pi) | round(0) | int -%}"
            + "{%- if el >= " + issMinElevation + " -%}"
            + "{%- set ns.out = ns.out + ['@iss,' ~ el ~ ',' ~ (states(" + e + ") | int(0))] -%}"
            + "{%- endif -%}{%- endif -%}";
    }

    private static String string(Map<String, Object> s, String key, String fallback) {
        Object v = s == null ? null : s.get(key);
        return v instanceof String ? (String) v : fallback;
    }

    private static int number(Map<String, Object> s, String key, int fallback, int min, int max) {
        Object v = s == null ? null : s.get(key);
        int n = v instanceof Number ? (int) Math.round(((Number) v).doubleValue()) : fallback;
        return Math.max(min, Math.min(max, n));
    }

    private static boolean bool(Map<String, Object> s, String key, boolean fallback) {
        Object v = s == null ? null : s.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }
}
