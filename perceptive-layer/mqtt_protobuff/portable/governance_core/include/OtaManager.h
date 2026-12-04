#ifndef OTAMANAGER_H
#define OTAMANAGER_H

#include <string>

class OtaManager {
  public:

  // False when the port has no firmware update support
  static bool available();

  // Downloads and applies the new version, then restarts. Returns only on failure
  // (or when there is nothing to do); msgOut carries the reason.
  static bool verify_and_update(const std::string& newVersion, std::string &urlCheck, std::string &newVersionSHA, std::string &msgOut, void (*onProgress)(void) = nullptr, bool force = false);

  // Confirms the running image after an update
  static void set_valid_version();

  static void set_invalid_version(std::string& reason);

  static bool verify_rollback(std::string& msgOut, std::string& outInvalidVer);

  // Commanded rollback: selects the previous image for the next boot
  static bool select_previous(std::string& msgOut);

  private:

  static bool download_OTA(std::string &urlBin, const std::string& newVersion, const std::string& newVersionSHA, std::string &msgOut, void (*onProgress)(void));
};

#endif
