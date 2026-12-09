import React, { useEffect, useRef, useState } from 'react';
import { ProfilePill, ProfilePillMenu } from './ProfilePill';
import { Users } from 'lucide-react';
import type { SharedSessionState, UserProfile } from '../types';

interface Props {
  users: UserProfile[];
  activeUser?: UserProfile | null;
  sessionState: SharedSessionState;
  weightEnabled: boolean;
  accentTextColor: string;
  compact?: boolean;
  onChange: (enabled: boolean, partnerIds?: string[]) => void;
}

export function WorkInControl({ users, activeUser, sessionState, weightEnabled, accentTextColor, compact, onChange }: Props) {
  const [open, setOpen] = useState(false);
  const container = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const enabled = sessionState.partnerModeEnabled;
  const choose = users.length > 2 && !enabled;
  const expanded = open && choose && !weightEnabled;

  useEffect(() => { setOpen(false); }, [activeUser?.id, choose, weightEnabled]);
  useEffect(() => {
    if (!expanded) return;
    const dismiss = (event: PointerEvent) => {
      if (!container.current?.contains(event.target as Node)) setOpen(false);
    };
    document.addEventListener('pointerdown', dismiss);
    return () => document.removeEventListener('pointerdown', dismiss);
  }, [expanded]);

  if (!activeUser || (!enabled && users.length < 2)) return null;
  const others = users.filter(user => user.id !== activeUser.id);
  const partner = enabled && sessionState.partnerUserIds.includes(activeUser.id) && others.find(user => sessionState.partnerUserIds.includes(user.id));
  const label = partner ? `Work In: ${activeUser.name} ⇄ ${partner.name}` : 'Work In';
  function select(id: string) {
    setOpen(false);
    trigger.current?.focus();
    if (!weightEnabled && activeUser) onChange(true, [activeUser.id, id]);
  }
  return (
    <div ref={container} className={compact ? undefined : 'relative'} onBlur={event => {
      if (!event.currentTarget.contains(event.relatedTarget)) setOpen(false);
    }} onKeyDown={event => {
      if (expanded && event.key === 'Escape') {
        setOpen(false);
        trigger.current?.focus();
      }
    }}>
      <button type="button" ref={trigger} aria-label={label} title={label}
        aria-expanded={choose ? expanded : undefined} disabled={!enabled && weightEnabled}
        className={`flex items-center font-bold ${compact ? 'gap-1 px-2.5 py-1.5 rounded-xl text-xs' : 'gap-2 px-4 py-3 rounded-2xl text-sm'} ${enabled ? '' : 'elevated-pill'}`}
        style={enabled ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor } : undefined}
        onClick={() => {
          if (enabled) onChange(false);
          else if (choose) setOpen(!open);
          else if (others.length === 1) select(others[0].id);
        }}>
        <Users size={compact ? 14 : 18} />
        {compact ? 'Work In' : label}
      </button>
      {expanded && (
        <ProfilePillMenu label="Choose a Work In partner" alignRight={compact}>
          {others.map(user => (
            <ProfilePill key={user.id} user={user} compact={compact} onClick={() => select(user.id)} />
          ))}
        </ProfilePillMenu>
      )}
    </div>
  );
}
