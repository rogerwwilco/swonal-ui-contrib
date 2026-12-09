import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: this pins the views' markup from their source. A motor change owed or refused, or a start
// or finish that failed, is told through a live region that stays mounted (a region inserted already holding its
// text is often not announced), and on the Companion the generic toast shows alongside it, never hidden by it.
function source(name: string): string {
  return fs.readFileSync(path.resolve(__dirname, `../src/client/src/components/${name}`), 'utf8').replace(/\r\n/g, '\n');
}

describe('motor notices are announced and hide no other feedback', () => {
  it('Companion: one live region always mounted, with the motor notice and the toast each on its own line', () => {
    const view = source('CompanionView.tsx');
    const region = view.indexOf('<div role="status" aria-live="polite"');
    expect(region, 'no persistent live region').toBeGreaterThanOrEqual(0);
    // Not inside a conditional: the line before it opens no `&& (`.
    const before = view.slice(view.lastIndexOf('\n', view.lastIndexOf('\n', region) - 1), region);
    expect(before).not.toContain('&& (');
    const body = view.slice(region, view.indexOf('{/* Main Content */}', region));
    expect(body).toContain('{swonal.motorNotice && (');
    expect(body).toContain('<span>{swonal.motorNotice}</span>');
    expect(body).toContain('{toast && (');
    expect(body).toContain('<span>{toast}</span>');
    expect(view).not.toContain('swonal.motorNotice || toast');
  });

  it('Kiosk: the motor notice live region stays mounted, hidden while empty', () => {
    const view = source('KioskView.tsx');
    const region = view.indexOf('role="status"');
    expect(region, 'no live region').toBeGreaterThanOrEqual(0);
    const open = view.lastIndexOf('<span', region);
    const lineStart = view.lastIndexOf('\n', view.lastIndexOf('\n', open) - 1);
    expect(view.slice(lineStart, open)).not.toContain('{swonal.motorNotice && (');
    const element = view.slice(open, view.indexOf('{overloadSuggestion?.ready && (', open));
    expect(element).toContain("'sr-only'");
    expect(element).toContain('{swonal.motorNotice && (');
    expect(element).toContain('<span>{swonal.motorNotice}</span>');
  });
});
