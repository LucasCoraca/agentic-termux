// Standard sizes, mm.
// ISO metric coarse: pitch, tap drill, close clearance hole, cap-head diameter and height, countersunk head diameter, nut across flats and height.
const M = {
  M2: [0.4, 1.6, 2.4, 3.8, 2, 4, 4, 1.6], "M2.5": [0.45, 2.05, 2.9, 4.5, 2.5, 5, 5, 2], M3: [0.5, 2.5, 3.4, 5.5, 3, 6, 5.5, 2.4],
  M4: [0.7, 3.3, 4.5, 7, 4, 8, 7, 3.2], M5: [0.8, 4.2, 5.5, 8.5, 5, 10, 8, 4.7], M6: [1, 5, 6.6, 10, 6, 12, 10, 5.2],
  M8: [1.25, 6.8, 9, 13, 8, 16, 13, 6.8], M10: [1.5, 8.5, 11, 16, 10, 20, 16, 8.4], M12: [1.75, 10.2, 13.5, 18, 12, 24, 18, 10.8],
  M16: [2, 14, 17.5, 24, 16, 32, 24, 14.8], M20: [2.5, 17.5, 22, 30, 20, 40, 30, 18],
};
// Unified coarse and fine: major diameter, threads per inch, tap drill, clearance.
const U = {
  "4-40": [2.845, 40, 2.26, 3.3], "6-32": [3.505, 32, 2.71, 3.9], "8-32": [4.166, 32, 3.45, 4.5], "10-24": [4.826, 24, 3.8, 5.2],
  "10-32": [4.826, 32, 4.04, 5.2], "1/4-20": [6.35, 20, 5.11, 6.8], "5/16-18": [7.938, 18, 6.53, 8.4], "3/8-16": [9.525, 16, 7.94, 10],
  "1/2-13": [12.7, 13, 10.72, 13.5],
};
// G pipe threads (ISO 228): major diameter, threads per inch, tap drill.
const G = { "G1/8": [9.728, 28, 8.8], "G1/4": [13.157, 19, 11.8], "G3/8": [16.662, 19, 15.25], "G1/2": [20.955, 14, 19], "G3/4": [26.441, 14, 24.5], G1: [33.249, 11, 30.75] };

export const threadNames = [...Object.keys(M), ...Object.keys(U), ...Object.keys(G)];
export function thread(name) {
  // M8x1 is a fine thread: the tap drill is the diameter less the pitch.
  const fine = /^(M\d+(?:\.\d+)?)x(\d+(?:\.\d+)?)$/.exec(name);
  const key = fine ? fine[1] : name;
  if (M[key]) {
    const [pitch, tap, clear, head, headHeight, sunk, nut, nutHeight] = M[key], major = Number(key.slice(1));
    const p = fine ? Number(fine[2]) : pitch;
    return { name, major, pitch: p, tap: fine ? major - p : tap, clear, head, headHeight, sunk, nut, nutHeight };
  }
  if (U[name]) { const [major, tpi, tap, clear] = U[name]; return { name, major, pitch: 25.4 / tpi, tap, clear, head: major * 1.55, headHeight: major, sunk: major * 2 }; }
  if (G[name]) { const [major, tpi, tap] = G[name]; return { name, major, pitch: 25.4 / tpi, tap, clear: major + 0.5 }; }
  return null;
}
