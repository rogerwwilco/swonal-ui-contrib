import React, { useEffect, useRef, useState } from 'react';
import { ProfilePill, ProfilePillMenu } from './ProfilePill';
import type { UserProfile } from '../types';

interface Props {
  users: UserProfile[];
  activeUserId?: string;
  onSelect: (id: string) => void;
  weightEnabled: boolean;
  compact?: boolean;
}

export function ProfileSwitcher({ users, activeUserId, onSelect, weightEnabled, compact = false }: Props) {
  const [open, setOpen] = useState(false);
  const container = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const dropdown = users.length > 2;
  const expanded = dropdown && open && !weightEnabled;

  useEffect(() => {
    if (!dropdown || weightEnabled) setOpen(false);
  }, [dropdown, weightEnabled]);

  useEffect(() => {
    if (!expanded) return;
    const closeOutside = (event: PointerEvent) => {
      if (!container.current?.contains(event.target as Node)) setOpen(false);
    };
    document.addEventListener('pointerdown', closeOutside);
    return () => document.removeEventListener('pointerdown', closeOutside);
  }, [expanded]);

  function pill(user: UserProfile, isTrigger = false) {
    return (
      <ProfilePill key={isTrigger ? 'profile-trigger' : user.id} user={user} compact={compact} active={user.id === activeUserId}
        expanded={isTrigger ? expanded : undefined} disabled={isTrigger && weightEnabled}
        buttonRef={isTrigger ? trigger : undefined}
        onClick={() => {
          if (isTrigger) {
            setOpen(!open);
          } else {
            setOpen(false);
            trigger.current?.focus();
            onSelect(user.id);
          }
        }} />
    );
  }

  if (!dropdown) return <div className="flex items-center gap-2 overflow-x-auto py-1 px-1">{users.map(user => pill(user))}</div>;

  return (
    <div ref={container} className="relative min-w-0"
      onBlur={(event) => { if (!event.currentTarget.contains(event.relatedTarget)) setOpen(false); }}
      onKeyDown={(event) => {
        if (expanded && event.key === 'Escape') {
          setOpen(false);
          trigger.current?.focus();
        }
      }}>
      {pill(users.find(user => user.id === activeUserId) ?? users[0], true)}
      {expanded && (
        <ProfilePillMenu label="Profiles">{users.map(user => pill(user))}</ProfilePillMenu>
      )}
    </div>
  );
}
