/*
 *  Tiny native helper executable for ending NVIDIA's Dolby Vision HDR mode 7
 *  state on Windows.
 *
 *  Current NVIDIA drivers ignore NV_HDR_MODE_OFF from the active process; its
 *  process-exit cleanup ends mode 7 when two processes set NV_HDR_MODE_SDR and
 *  the later one exits first. Running this as a 15 KB native exe avoids
 *  spawning the JVM host process.
 *
 *  Adapted from dane-9/xbmc-windows-dv (DolbyVisionOutput.cpp RunExitHelper).
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shellapi.h>

#include <cstdlib>
#include <cwchar>
#include <string>

#include <nvapi.h>

namespace
{

bool RunPartner(NvU32 displayId)
{
  wchar_t path[MAX_PATH]{};
  if (GetModuleFileNameW(nullptr, path, MAX_PATH) == 0)
    return false;
  std::wstring cmd = L"\"" + std::wstring(path) + L"\" " + std::to_wstring(displayId) + L" partner";
  STARTUPINFOW startup{};
  startup.cb = sizeof(startup);
  PROCESS_INFORMATION proc{};
  if (!CreateProcessW(path, cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr,
                      &startup, &proc))
    return false;
  CloseHandle(proc.hThread);
  const bool exited = WaitForSingleObject(proc.hProcess, 5000) == WAIT_OBJECT_0;
  DWORD exitCode = 1;
  if (exited)
    GetExitCodeProcess(proc.hProcess, &exitCode);
  CloseHandle(proc.hProcess);
  return exited && exitCode == 0;
}

} // namespace

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int)
{
  int argc = 0;
  LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc);
  if (!argv || argc < 2)
  {
    if (argv)
      LocalFree(argv);
    return 1;
  }

  const NvU32 displayId = static_cast<NvU32>(wcstoul(argv[1], nullptr, 10));
  const bool partner = argc >= 3 && wcscmp(argv[2], L"partner") == 0;
  LocalFree(argv);

  if (NvAPI_Initialize() != NVAPI_OK)
    return 1;

  NV_HDR_COLOR_DATA hdr{};
  hdr.version = NV_HDR_COLOR_DATA_VER;
  hdr.cmd = NV_HDR_CMD_SET;
  hdr.hdrMode = NV_HDR_MODE_SDR;
  bool ok = NvAPI_Disp_HdrColorControl(displayId, &hdr) == NVAPI_OK;
  if (ok && !partner)
    ok = RunPartner(displayId);

  NvAPI_Unload();
  return ok ? 0 : 1;
}
