#include <flutter/dart_project.h>
#include <flutter/flutter_view_controller.h>
#include <tchar.h>
#include <uni_links_desktop/uni_links_desktop_plugin.h>
#include <windows.h>

#include <algorithm>
#include <cstdint>
#include <iostream>
#include <string>

#include "win32_desktop.h"
#include "flutter_window.h"
#include "utils.h"

typedef char** (*FUNC_RUSTDESK_CORE_MAIN)(int*);
typedef void (*FUNC_RUSTDESK_FREE_ARGS)( char**, int);
typedef int (*FUNC_RUSTDESK_GET_APP_NAME)(wchar_t*, int);
typedef int (*FUNC_APP_LOCK_ENSURE_UNLOCKED)(INT_PTR parent);
/// Note: `--server`, `--service` are already handled in [core_main.rs].
const std::vector<std::string> parameters_white_list = {"--install", "--cm"};

const wchar_t* getWindowClassName();

/// Ask the Rust core to verify the application lock before the main window is
/// shown. This covers both a newly launched UI and an existing hidden window
/// reached from the tray/desktop shortcut. Returns false when the user cancels.
static bool EnsureMainWindowUnlocked(HINSTANCE dll, HWND owner) {
  auto ensure_unlocked = reinterpret_cast<FUNC_APP_LOCK_ENSURE_UNLOCKED>(
      ::GetProcAddress(dll, "app_lock_ensure_unlocked"));
  if (!ensure_unlocked) return true;
  // A hidden/minimized owner can make the modal dialog hard to see.
  if (owner && (!::IsWindowVisible(owner) || ::IsIconic(owner))) {
    owner = nullptr;
  }
  return ensure_unlocked(reinterpret_cast<INT_PTR>(owner)) == 1;
}

/// Returns true when the raw command line is a plain main-window launch
/// (desktop/start-menu shortcut, IPC relaunch, tray restore or quick support).
/// Outbound remote sessions, uni links, install and connection-manager pages
/// are not the main window and must keep working without the app lock.
static bool IsMainWindowLaunch(const std::vector<std::string>& args) {
  for (const auto& arg : args) {
    if (arg == "--install" || arg == "--cm" || arg == "--connect" ||
        arg == "--play" || arg == "--file-transfer" || arg == "--view-camera" ||
        arg == "--port-forward" || arg == "--terminal" || arg == "--rdp") {
      return false;
    }
  }
  if (!args.empty() && args[0].find("://") != std::string::npos) {
    return false;
  }
  return true;
}

int APIENTRY wWinMain(_In_ HINSTANCE instance, _In_opt_ HINSTANCE prev,
                      _In_ wchar_t *command_line, _In_ int show_command)
{
  HINSTANCE hInstance = LoadLibraryA("librustdesk.dll");
  if (!hInstance)
  {
    std::cout << "Failed to load librustdesk.dll." << std::endl;
    return EXIT_FAILURE;
  }
  FUNC_RUSTDESK_CORE_MAIN rustdesk_core_main =
      (FUNC_RUSTDESK_CORE_MAIN)GetProcAddress(hInstance, "rustdesk_core_main_args");
  if (!rustdesk_core_main)
  {
    std::cout << "Failed to get rustdesk_core_main." << std::endl;
    return EXIT_FAILURE;
  }
  FUNC_RUSTDESK_FREE_ARGS free_c_args =
      (FUNC_RUSTDESK_FREE_ARGS)GetProcAddress(hInstance, "free_c_args");
  if (!free_c_args)
  {
    std::cout << "Failed to get free_c_args." << std::endl;
    return EXIT_FAILURE;
  }
  std::vector<std::string> command_line_arguments =
      GetCommandLineArguments();
  // Remove possible trailing whitespace from command line arguments
  for (auto& argument : command_line_arguments) {
    argument.erase(argument.find_last_not_of(" \n\r\t"));
  }
  const bool tray_open =
      std::find(command_line_arguments.begin(), command_line_arguments.end(),
                "--tray-open") != command_line_arguments.end();
  const bool main_window_launch = IsMainWindowLaunch(command_line_arguments);

  int args_len = 0;
  char** c_args = rustdesk_core_main(&args_len);
  if (!c_args)
  {
    std::string args_str = "";
    for (const auto& argument : command_line_arguments) {
      args_str += (argument + " ");
    }
    // std::cout << "RustDesk [" << args_str << "], core returns false, exiting without launching Flutter app." << std::endl;
    return EXIT_SUCCESS;
  }
  std::vector<std::string> rust_args(c_args, c_args + args_len);
  free_c_args(c_args, args_len);

  std::wstring app_name = L"RustDesk";
  FUNC_RUSTDESK_GET_APP_NAME get_rustdesk_app_name = (FUNC_RUSTDESK_GET_APP_NAME)GetProcAddress(hInstance, "get_rustdesk_app_name");
  if (get_rustdesk_app_name) {
    wchar_t app_name_buffer[512] = {0};
    if (get_rustdesk_app_name(app_name_buffer, 512) == 0) {
      app_name = std::wstring(app_name_buffer);
    }
  }

  // Uri links dispatch
  HWND hwnd = ::FindWindowW(getWindowClassName(), app_name.c_str());
  if (hwnd != NULL) {
    // Allow multiple flutter instances when being executed by parameters
    // contained in whitelists.
    bool allow_multiple_instances = false;
    for (auto& whitelist_param : parameters_white_list) {
      allow_multiple_instances =
          allow_multiple_instances ||
          std::find(command_line_arguments.begin(),
                    command_line_arguments.end(),
                    whitelist_param) != command_line_arguments.end();
    }
    if (!allow_multiple_instances) {
      // Rust strips --no-server before returning args to Flutter, but it is
      // still present in the raw command line. Treat it as a main-window
      // activation rather than a remote-session invocation.
      bool only_no_server =
          command_line_arguments.size() == 1 &&
          command_line_arguments[0] == "--no-server";
      if (!command_line_arguments.empty() && !only_no_server && !tray_open) {
        // Remote-control/file-transfer/URL invocations must keep working; the
        // application lock protects the main window, not outbound sessions.
        DispatchToUniLinksDesktop(hwnd);
      } else {
        // A tray restore always requires the password, even if Win32 reports
        // the window as visible (Flutter may only make it transparent or move
        // it off-screen). Ordinary shortcut activation only gates a hidden or
        // minimized window; focusing an already visible window stays prompt-free.
        if ((tray_open || !::IsWindowVisible(hwnd) || ::IsIconic(hwnd)) &&
            !EnsureMainWindowUnlocked(hInstance, hwnd)) {
          return EXIT_FAILURE;
        }
        // Not called with arguments, or just open the app shortcut on desktop.
        // So we just show the main window instead.
        ::ShowWindow(hwnd, SW_NORMAL);
        ::SetForegroundWindow(hwnd);
      }
      return EXIT_FAILURE;
    }
  }

  // Attach to console when present (e.g., 'flutter run') or create a
  // new console when running with a debugger.
  if (!::AttachConsole(ATTACH_PARENT_PROCESS) && ::IsDebuggerPresent())
  {
    CreateAndAttachConsole();
  }

  // Initialize COM, so that it is available for use in the library and/or
  // plugins.
  ::CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

  flutter::DartProject project(L"data");
  // connection manager hide icon from taskbar
  bool is_cm_page = false;
  auto cmParam = std::string("--cm");
  if (!command_line_arguments.empty() && command_line_arguments.front().compare(0, cmParam.size(), cmParam.c_str()) == 0) {
    is_cm_page = true;
  }
  bool is_install_page = false;
  auto installParam = std::string("--install");
  if (!command_line_arguments.empty() && command_line_arguments.front().compare(0, installParam.size(), installParam.c_str()) == 0) {
    is_install_page = true;
  }

  // Remove the runner-only marker before passing args to Dart.
  command_line_arguments.erase(
      std::remove(command_line_arguments.begin(), command_line_arguments.end(),
                  "--tray-open"),
      command_line_arguments.end());
  command_line_arguments.insert(command_line_arguments.end(), rust_args.begin(), rust_args.end());
  project.set_dart_entrypoint_arguments(std::move(command_line_arguments));

  // The previous UI process may have exited while the tray stayed alive (e.g.
  // right after boot or an upgrade), in which case there is no existing HWND
  // to gate. Plain main-window launches such as double-clicking the desktop
  // shortcut or restoring from the tray must unlock before the window exists.
  if ((tray_open || main_window_launch) &&
      !EnsureMainWindowUnlocked(hInstance, nullptr)) {
    return EXIT_FAILURE;
  }

  FlutterWindow window(project);

  // Get primary monitor's work area.
  Win32Window::Point workarea_origin(0, 0);
  Win32Window::Size workarea_size(0, 0);

  Win32Desktop::GetWorkArea(workarea_origin, workarea_size);

  // Compute window bounds for default main window position: (10, 10) x(800, 600)
  Win32Window::Point relative_origin(10, 10);

  Win32Window::Point origin(workarea_origin.x + relative_origin.x, workarea_origin.y + relative_origin.y);
  Win32Window::Size size(800u, 600u);

  // Fit the window to the monitor's work area.
  Win32Desktop::FitToWorkArea(origin, size);

  std::wstring window_title;
  if (is_cm_page) {
    window_title = app_name + L" - Connection Manager";
  } else if (is_install_page) {
    window_title = app_name + L" - Install";
  } else {
    window_title = app_name;
  }
  if (!window.CreateAndShow(window_title, origin, size, !is_cm_page)) {
      return EXIT_FAILURE;
  }
  window.SetQuitOnClose(true);

  ::MSG msg;
  while (::GetMessage(&msg, nullptr, 0, 0))
  {
    ::TranslateMessage(&msg);
    ::DispatchMessage(&msg);
  }

  ::CoUninitialize();
  return EXIT_SUCCESS;
}
