import React, { useEffect, useState } from 'react';
import { Link, NavLink, useLocation } from 'react-router-dom';
import { Menu, X } from 'lucide-react';
import { logout } from '../services/auth';

const LINKS = [
  { to: '/', label: 'Dashboard', end: true },
  { to: '/screener', label: 'Screener' },
  { to: '/radars', label: 'Radars' },
  { to: '/ai-analysis', label: 'AI Analysis' },
  { to: '/backtesting', label: 'Backtesting' },
  { to: '/accuracy', label: 'Accuracy' },
];

const linkClass = ({ isActive }: { isActive: boolean }) =>
  `px-3 py-1.5 rounded-lg transition-colors duration-200 ${
    isActive ? 'bg-indigo-500/20 text-indigo-200' : 'hover:bg-white/5 hover:text-slate-100'
  }`;

const Navbar = () => {
  const [open, setOpen] = useState(false);
  const location = useLocation();

  // Close the mobile menu after navigating.
  useEffect(() => setOpen(false), [location.pathname]);

  const handleSignOut = async () => {
    await logout();
    window.location.assign('/');
  };

  const signOut = (
    <button
      type="button"
      onClick={handleSignOut}
      className="px-3 py-1.5 rounded-lg transition-colors duration-200 hover:bg-white/5 hover:text-slate-100 text-left"
    >
      Sign out
    </button>
  );

  return (
    <nav
      className="sticky top-0 z-40 px-4 py-3 backdrop-blur-sm border-b"
      style={{ background: 'var(--header-bg)', borderColor: 'var(--header-border)', color: 'var(--text-secondary)' }}
    >
      <div className="container mx-auto flex justify-between items-center">
        <Link to="/" className="text-xl font-bold transition-colors duration-200 hover:brightness-110" style={{ color: 'var(--text-primary)' }}>
          StockPulse
        </Link>

        <div className="hidden lg:flex items-center gap-1 text-sm">
          {LINKS.map((link) => (
            <NavLink key={link.to} to={link.to} end={link.end} className={linkClass}>
              {link.label}
            </NavLink>
          ))}
          <span className="w-px h-5 bg-slate-600/60 mx-2" aria-hidden="true" />
          {signOut}
        </div>

        <button
          type="button"
          className="lg:hidden p-2 rounded-lg hover:bg-white/5"
          aria-label={open ? 'Close menu' : 'Open menu'}
          aria-expanded={open}
          onClick={() => setOpen((v) => !v)}
          style={{ color: 'var(--text-primary)' }}
        >
          {open ? <X className="w-5 h-5" /> : <Menu className="w-5 h-5" />}
        </button>
      </div>

      {open && (
        <div className="lg:hidden container mx-auto mt-3 flex flex-col gap-1 text-sm">
          {LINKS.map((link) => (
            <NavLink key={link.to} to={link.to} end={link.end} className={linkClass}>
              {link.label}
            </NavLink>
          ))}
          {signOut}
        </div>
      )}
    </nav>
  );
};

export default Navbar;
