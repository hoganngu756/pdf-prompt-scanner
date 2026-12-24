import React from 'react';
import ReactDOM from 'react-dom/client';
import App from './App';
// Served with the app rather than from Google Fonts, so loading the page sends
// nothing to Google. Each face covers one character range, and the browser
// downloads only the ranges a page uses.
import '@fontsource-variable/inter/wght.css';
import '@fontsource/ibm-plex-mono/400.css';
import '@fontsource/ibm-plex-mono/500.css';
import './index.css';

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>
);
