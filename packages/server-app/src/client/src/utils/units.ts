export type WeightUnit = 'LB' | 'KG';

export const LB_TO_KG = 0.45359237;
export const KG_TO_LB = 1 / LB_TO_KG;

export function formatDisplayWeight(weightLb: number, unit: WeightUnit, exact = false): number {
  if (unit === 'KG') {
    const kg = weightLb * LB_TO_KG;
    return exact ? Math.round(kg * 10) / 10 : Math.round(kg * 2) / 2;
  }
  return Math.round(weightLb * 10) / 10;
}

export function stepDisplayWeight(
  currentWeightLb: number,
  deltaInUnit: number,
  unit: WeightUnit
): number {
  if (unit === 'KG') {
    const currentKg = formatDisplayWeight(currentWeightLb, 'KG');
    const nextKg = currentKg + deltaInUnit;
    const rawLb = nextKg * KG_TO_LB;
    const roundedLb = Math.round(rawLb * 2) / 2;
    return Math.min(200, Math.max(5, roundedLb));
  }
  const nextLb = Math.round((currentWeightLb + deltaInUnit) * 2) / 2;
  return Math.min(200, Math.max(5, nextLb));
}

/** Modes whose modifier % adds load on top of the base weight (the daemon counts it toward the max). */
const LOAD_ADDING_MODES = [
  'eccentric',
  'chains',
  'smart_flex',
  'bell_eccentric',
  'reverse_chains_eccentric',
  'chains_eccentric',
  'quadratic_eccentric',
  'perturbation',
  'reverse_chains',
  'eccentric_reduction',
];

/** Starting modifier % when switching into a mode (matches the kiosk's Units.dynamicModeDefaultPct). */
export function dynamicModeDefaultPct(mode: string): number {
  return LOAD_ADDING_MODES.includes(mode) ? 25 : 0;
}

/**
 * The modifier % a mode actually uses: 0-60 for Eccentric, Smart Flex, and experimental curve modes,
 * 0-100 for Chains, 0 for the rest. The motor board applies no more than that, and the kiosk sends
 * no more (Units.effectiveModifierPct), so the companion sends this value and sizes the base with it.
 */
export function effectiveModifierPct(mode: string, modifierPct: number): number {
  const pct = Number.isFinite(modifierPct) ? Math.round(modifierPct) : 0;
  if (mode === 'chains') return Math.min(100, Math.max(0, pct));
  if (LOAD_ADDING_MODES.includes(mode)) return Math.min(60, Math.max(0, pct));
  return 0;
}

/**
 * Base weight to send for `profile`: within 5-200 lb, and lowered when the mode's added
 * percentage (the effective one, see effectiveModifierPct) would take the total
 * (base x (1 + pct)) over 200 lb, which the daemon refuses.
 * Matches the kiosk's Units.clampWeightForDynamicMode.
 */
export function safeBaseWeightLb(weightLb: number, profile: string, modifierPct: number): number {
  const clamped = Math.min(200, Math.max(5, Math.round(weightLb * 2) / 2));
  const multiplier = 1 + effectiveModifierPct(profile, modifierPct) / 100;
  return clamped * multiplier > 200 ? Math.max(5, Math.floor((200 / multiplier) * 2) / 2) : clamped;
}

/**
 * The `set_weight` fields for a load: the effective modifier % and the base sized with it, so the
 * daemon checks the same total the lifter gets. Same as the kiosk's weightCommandFor.
 */
export function setWeightCommand(
  weightLb: number,
  profile: string,
  modifierPct: number
): { weight_lb: number; modifier_pct: number } {
  const pct = effectiveModifierPct(profile, modifierPct);
  return { weight_lb: safeBaseWeightLb(weightLb, profile, pct), modifier_pct: pct };
}

export function hexToRgba(hex: string, alpha: number): string {
  const clean = hex.replace('#', '');
  const full =
    clean.length === 3
      ? clean
          .split('')
          .map((c) => c + c)
          .join('')
      : clean;
  const num = parseInt(full, 16);
  if (Number.isNaN(num)) return `rgba(0, 240, 255, ${alpha})`;
  const r = (num >> 16) & 255;
  const g = (num >> 8) & 255;
  const b = num & 255;
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
}

/**
 * Returns crisp #FFFFFF or #07090E text color based on WCAG relative luminance
 * of the active accent color so buttons and badges (e.g. #FF007A vs #CCFF00)
 * always maintain high contrast.
 */
export function getContrastTextColor(hex: string): string {
  const clean = hex.replace('#', '');
  const full =
    clean.length === 3
      ? clean
          .split('')
          .map((c) => c + c)
          .join('')
      : clean;
  const num = parseInt(full, 16);
  if (Number.isNaN(num)) return '#07090E';
  const toLinear = (c: number) => {
    const s = c / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  };
  const lum =
    0.2126 * toLinear((num >> 16) & 255) +
    0.7152 * toLinear((num >> 8) & 255) +
    0.0722 * toLinear(num & 255);
  return lum > 0.42 ? '#07090E' : '#FFFFFF';
}
