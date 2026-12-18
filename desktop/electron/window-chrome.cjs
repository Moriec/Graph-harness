// Keep native caption buttons and Windows Snap Layouts in the workspace header.
const windows = process.platform === 'win32';

exports.windowChrome = {
  backgroundColor: '#212121',
  ...(windows && {
    autoHideMenuBar: true,
    titleBarStyle: 'hidden',
    titleBarOverlay: { color: '#212121', symbolColor: '#f2f2f2', height: 50 },
  }),
};

exports.installWindowMenu = (window, Menu) => {
  if (!windows) return;
  // The hidden title bar has no menu strip. Keep the application menu reachable.
  window.webContents.on('before-input-event', (event, input) => {
    if (input.type !== 'keyDown' || input.isAutoRepeat || input.control || input.shift || input.meta) return;
    if (input.key !== 'F10' && !(input.alt && input.code === 'KeyF')) return;
    const menu = Menu.getApplicationMenu();
    if (!menu) return;
    event.preventDefault();
    menu.popup({ window, x: 8, y: 50 });
  });
};
