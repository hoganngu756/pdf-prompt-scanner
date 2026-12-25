import { ShieldCheck } from 'lucide-react';
import { TABS, type TabId } from '../tabs';

interface HeaderProps {
  activeTab: TabId;
}

export default function Header({ activeTab }: HeaderProps) {
  return (
    <header>
      <div className="header-left">
        <ShieldCheck size={18} className="logo-mark" />
        <h1 className="main-logo">PDF Prompt Scanner</h1>
      </div>
      {/* Icons dropped from the nav: three short words need no glyphs, and
          removing them lets the active-tab rule carry the state on its own. */}
      <nav className="header-tabs">
        {TABS.map((tab) => (
          // Links, not buttons: each tab is a place with its own address, so it
          // can be opened in a new tab or copied, and the browser keeps the history
          <a
            key={tab.id}
            href={`#${tab.id}`}
            className={`tab-btn ${activeTab === tab.id ? 'active' : ''}`}
            aria-current={activeTab === tab.id ? 'page' : undefined}
          >
            {tab.label}
          </a>
        ))}
      </nav>
    </header>
  );
}
