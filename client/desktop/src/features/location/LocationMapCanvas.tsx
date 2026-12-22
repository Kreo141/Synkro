import { useEffect, useRef, useState } from "react";
import type { LocationFix } from "../../contracts/v1.ts";
import { buildAccuracyCircleCoordinates } from "./store.ts";

export interface LocationMapCanvasProps {
  latestFix: LocationFix | null;
  history: LocationFix[];
}

const OSM_RASTER_STYLE = {
  version: 8 as const,
  sources: {
    "osm-tiles": {
      type: "raster" as const,
      tiles: ["https://tile.openstreetmap.org/{z}/{x}/{y}.png"],
      tileSize: 256,
      attribution: "© OpenStreetMap contributors",
    },
  },
  layers: [
    {
      id: "osm-tiles-layer",
      type: "raster" as const,
      source: "osm-tiles",
      minzoom: 0,
      maxzoom: 19,
    },
  ],
};

/**
 * MapLibre GL JS + OpenStreetMap interactive canvas rendering:
 * - Current device marker pin
 * - Geodesic accuracy radius circle polygon
 * - Historical breadcrumb trail polyline
 * Gracefully degrades in SSR / WebGL-less environments.
 */
export function LocationMapCanvas({
  latestFix,
  history,
}: LocationMapCanvasProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const mapRef = useRef<any>(null);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const markerRef = useRef<any>(null);
  const [mapReady, setMapReady] = useState(false);
  const [mapError, setMapError] = useState<string | null>(null);

  useEffect(() => {
    if (typeof window === "undefined" || !containerRef.current) return;
    let disposed = false;

    void (async () => {
      try {
        await import("maplibre-gl/dist/maplibre-gl.css");
        const maplibregl = await import("maplibre-gl");
        if (disposed || !containerRef.current) return;

        const initialCenter: [number, number] = latestFix
          ? [latestFix.longitude, latestFix.latitude]
          : [0, 20];

        const map = new maplibregl.Map({
          container: containerRef.current,
          style: OSM_RASTER_STYLE,
          center: initialCenter,
          zoom: latestFix ? 15 : 2,
        });

        map.addControl(new maplibregl.NavigationControl(), "top-right");

        map.on("load", () => {
          if (disposed) return;

          map.addSource("synkro-accuracy-circle", {
            type: "geojson",
            data: { type: "FeatureCollection", features: [] },
          });
          map.addLayer({
            id: "synkro-accuracy-fill",
            type: "fill",
            source: "synkro-accuracy-circle",
            paint: {
              "fill-color": "#38bdf8",
              "fill-opacity": 0.2,
            },
          });
          map.addLayer({
            id: "synkro-accuracy-outline",
            type: "line",
            source: "synkro-accuracy-circle",
            paint: {
              "line-color": "#38bdf8",
              "line-width": 2,
              "line-opacity": 0.75,
            },
          });

          map.addSource("synkro-breadcrumb-trail", {
            type: "geojson",
            data: { type: "FeatureCollection", features: [] },
          });
          map.addLayer({
            id: "synkro-breadcrumb-line",
            type: "line",
            source: "synkro-breadcrumb-trail",
            paint: {
              "line-color": "#34d399",
              "line-width": 3,
              "line-opacity": 0.85,
            },
          });

          mapRef.current = map;
          setMapReady(true);
        });

        map.on("error", () => {
          // Keep tile network hiccups non-fatal so UI remains usable offline
        });
      } catch (err) {
        if (!disposed) {
          setMapError(
            err instanceof Error
              ? err.message
              : "WebGL / MapLibre GL unavailable in this environment.",
          );
        }
      }
    })();

    return () => {
      disposed = true;
      if (markerRef.current) {
        markerRef.current.remove();
        markerRef.current = null;
      }
      if (mapRef.current) {
        mapRef.current.remove();
        mapRef.current = null;
      }
      setMapReady(false);
    };
  }, []);

  useEffect(() => {
    const map = mapRef.current;
    if (!mapReady || !map) return;

    void (async () => {
      const maplibregl = await import("maplibre-gl");
      const accuracySource = map.getSource("synkro-accuracy-circle");
      const trailSource = map.getSource("synkro-breadcrumb-trail");

      if (latestFix) {
        const circleCoords = buildAccuracyCircleCoordinates(
          latestFix.latitude,
          latestFix.longitude,
          latestFix.accuracy_meters,
        );
        accuracySource?.setData({
          type: "Feature",
          geometry: {
            type: "Polygon",
            coordinates: [circleCoords],
          },
          properties: {},
        });

        if (!markerRef.current) {
          markerRef.current = new maplibregl.Marker({ color: "#0ea5e9" })
            .setLngLat([latestFix.longitude, latestFix.latitude])
            .addTo(map);
        } else {
          markerRef.current.setLngLat([latestFix.longitude, latestFix.latitude]);
        }

        map.flyTo({
          center: [latestFix.longitude, latestFix.latitude],
          zoom: Math.max(map.getZoom(), 14),
          essential: true,
        });
      } else {
        accuracySource?.setData({ type: "FeatureCollection", features: [] });
        if (markerRef.current) {
          markerRef.current.remove();
          markerRef.current = null;
        }
      }

      const orderedTrail = [...history].reverse();
      if (orderedTrail.length >= 2) {
        trailSource?.setData({
          type: "Feature",
          geometry: {
            type: "LineString",
            coordinates: orderedTrail.map((pt) => [pt.longitude, pt.latitude]),
          },
          properties: {},
        });
      } else {
        trailSource?.setData({ type: "FeatureCollection", features: [] });
      }
    })();
  }, [mapReady, latestFix, history]);

  return (
    <div className="relative h-[360px] w-full overflow-hidden rounded-xl border border-slate-800 bg-slate-950">
      <div
        ref={containerRef}
        data-testid="location-maplibre-canvas"
        className="h-full w-full"
      />
      {!mapReady && (
        <div className="pointer-events-none absolute inset-0 flex flex-col items-center justify-center bg-slate-950/85 p-4 text-center text-xs text-slate-400">
          <p className="font-medium text-slate-200">
            MapLibre GL · OpenStreetMap
          </p>
          <p className="mt-1">
            {mapError
              ? mapError
              : latestFix
                ? `Fix: ${latestFix.latitude.toFixed(5)}, ${latestFix.longitude.toFixed(5)} (±${Math.round(latestFix.accuracy_meters)}m)`
                : "No location fix acquired yet. Request an on-demand fix or enable periodic tracking."}
          </p>
        </div>
      )}
    </div>
  );
}
