import { describe, expect, it } from 'vitest';
import { restFieldForStep } from '../src/client/src/utils/setPlan';
import type { RoutineStep } from '../src/client/src/types';

const step = (restSeconds: number) => ({ restSeconds }) as RoutineStep;

describe('restFieldForStep (the rest a Companion sends with a logged set)', () => {
  it('sends the routine step\'s own rest, 0 included', () => {
    expect(restFieldForStep(step(75))).toEqual({ restSeconds: 75 });
    expect(restFieldForStep(step(0))).toEqual({ restSeconds: 0 });
  });

  it('leaves it out in a free lift, so the kiosk uses the lifter\'s Default Rest', () => {
    expect(restFieldForStep(null)).toEqual({});
    expect(restFieldForStep(undefined)).toEqual({});
    expect(JSON.parse(JSON.stringify({ a: 1, ...restFieldForStep(null) }))).toEqual({ a: 1 });
  });
});
