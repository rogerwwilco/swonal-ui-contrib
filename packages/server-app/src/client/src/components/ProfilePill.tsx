import React from 'react';
import { ChevronDown } from 'lucide-react';
import type { UserProfile } from '../types';
import { getContrastTextColor } from '../utils/units';

interface Props {
  user: UserProfile;
  compact?: boolean;
  active?: boolean;
  expanded?: boolean;
  disabled?: boolean;
  buttonRef?: React.Ref<HTMLButtonElement>;
  onClick: () => void;
}

export function ProfilePill({ user, compact, active = false, expanded, disabled, buttonRef, onClick }: Props) {
  const isTrigger = expanded !== undefined;
  const accent = user.accentColor;
  const shape = compact
    ? 'gap-1.5 px-3 py-1.5 rounded-full text-xs'
    : 'gap-2.5 px-4 py-2.5 rounded-2xl';
  const emphasis = active
    ? (compact ? '' : 'ring-2 shadow-lg')
    : 'elevated-pill opacity-70 hover:opacity-100';
  return (
    <button
      ref={buttonRef}
      type="button"
      aria-label={isTrigger ? `Switch profile, current profile: ${active ? user.name : 'none'}` : user.name}
      aria-expanded={expanded}
      aria-pressed={isTrigger ? undefined : active}
      disabled={disabled}
      onClick={onClick}
      className={`flex items-center max-w-full shrink-0 font-bold transition ${shape} ${emphasis}`}
      style={active ? (compact
        ? { backgroundColor: accent, color: getContrastTextColor(accent) }
        : { backgroundColor: 'var(--accent-muted)', borderColor: accent, boxShadow: '0 0 20px var(--accent-glow)' }) : undefined}
    >
      {!compact && (
        <span aria-hidden="true" className="w-9 h-9 shrink-0 rounded-full flex items-center justify-center text-sm font-black"
          style={{ backgroundColor: accent, color: getContrastTextColor(accent) }}>
          {user.name.slice(0, 1).toUpperCase()}
        </span>
      )}
      <span className={compact ? 'truncate' : 'text-base truncate'}>{isTrigger && !active ? 'Select profile' : user.name}</span>
      {isTrigger && <ChevronDown aria-hidden="true" size={16} className="shrink-0" />}
    </button>
  );
}

export function ProfilePillMenu({ label, children, alignRight }: { label: string; children: React.ReactNode; alignRight?: boolean }) {
  return (
    <div role="group" aria-label={label} className={`absolute z-30 top-full mt-2 w-max max-h-[50vh] overflow-y-auto flex flex-col items-stretch gap-2 p-3 rounded-2xl border shadow-xl ${alignRight ? 'right-0 max-w-[80vw]' : 'left-0 max-w-[80vw]'}`}
      style={{ backgroundColor: 'var(--bg-canvas)', backgroundImage: 'var(--bg-surface)', borderColor: 'var(--border-subtle)' }}>
      {children}
    </div>
  );
}
