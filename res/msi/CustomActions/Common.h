#pragma once

#include <Windows.h>
#include <string>

bool AddFirewallRule(bool add, LPWSTR exeName, LPWSTR exeFile);

// Three-state result of querying a Windows service. A missing service must not
// be treated the same as a service the user deliberately stopped.
#define RD_SERVICE_NOT_EXIST 0
#define RD_SERVICE_STOPPED 1
#define RD_SERVICE_RUNNING 2

// Returns one of RD_SERVICE_NOT_EXIST / RD_SERVICE_STOPPED / RD_SERVICE_RUNNING.
int GetServiceStateW(LPCWSTR serviceName);
bool QueryServiceStatusExW(LPCWSTR serviceName, SERVICE_STATUS_PROCESS* status);
bool IsServiceRunningW(LPCWSTR serviceName);
bool MyCreateServiceW(LPCWSTR serviceName, LPCWSTR displayName, LPCWSTR binaryPath);
bool MyDeleteServiceW(LPCWSTR serviceName);
bool MyStartServiceW(LPCWSTR serviceName);
bool MyStopServiceW(LPCWSTR serviceName);

std::wstring ReadConfig(const std::wstring& filename, const std::wstring& key);

void UninstallDriver(LPCWSTR hardwareId, BOOL &rebootRequired);

namespace RemotePrinter
{
    VOID installUpdatePrinter(const std::wstring& installFolder);
    VOID uninstallPrinter();
}
