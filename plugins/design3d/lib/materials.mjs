// Typical figures from makers' data sheets. density g/cm³; E and yield in MPa; `layers` is how much of the strength is
// left when a printed part is pulled apart across its layers.
const table = {
  PLA: [1.24, 3300, 0.36, 50, "print", 0.5], PETG: [1.27, 2000, 0.38, 45, "print", 0.6], ABS: [1.04, 2100, 0.37, 38, "print", 0.5],
  ASA: [1.07, 2000, 0.37, 40, "print", 0.55], TPU: [1.21, 30, 0.45, 8, "print", 0.7], PC: [1.20, 2300, 0.37, 58, "print", 0.55],
  PA12: [1.01, 1650, 0.39, 45, "print", 0.8], "PA6-CF": [1.17, 5000, 0.36, 75, "print", 0.4], Resin: [1.18, 2600, 0.38, 50, "print", 0.9],
  "Steel": [7.85, 205000, 0.29, 250], "Spring steel": [7.85, 206000, 0.29, 1200], "Stainless steel": [8.0, 193000, 0.29, 215],
  "Aluminium 6061": [2.70, 69000, 0.33, 276], "Aluminium 6082": [2.70, 70000, 0.33, 260], Brass: [8.5, 100000, 0.34, 200],
  Bronze: [8.8, 110000, 0.34, 150], Titanium: [4.43, 114000, 0.34, 880], POM: [1.41, 2900, 0.37, 65], Nylon: [1.14, 2700, 0.39, 60],
  HDPE: [0.95, 1000, 0.42, 26], PTFE: [2.2, 500, 0.46, 20], Acrylic: [1.18, 3000, 0.37, 65], Rubber: [1.2, 5, 0.49, 5],
  Plywood: [0.65, 8000, 0.3, 30], MDF: [0.75, 3000, 0.3, 18], Oak: [0.72, 11000, 0.35, 45], Pine: [0.51, 9000, 0.35, 35],
};
const others = { "Aluminum 6061": "Aluminium 6061", Aluminium: "Aluminium 6061", Aluminum: "Aluminium 6061", Delrin: "POM", PA: "Nylon",
  "Stainless": "Stainless steel", "PA6CF": "PA6-CF" };

export const materialNames = Object.keys(table);
export function material(name) {
  const key = materialNames.concat(Object.keys(others)).find(k => k.toLowerCase() === String(name).toLowerCase());
  if (!key) return null;
  const known = others[key] ?? key, [density, E, nu, strength, process, layers] = table[known];
  return { name: known, density: density / 1000, E, nu, yield: strength, printed: process === "print", layers: layers ?? 1 };
}
