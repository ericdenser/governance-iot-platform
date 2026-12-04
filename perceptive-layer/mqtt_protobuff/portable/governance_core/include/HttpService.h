#ifndef HTTPSERVICE_H
#define HTTPSERVICE_H

#include <string>

class HttpService {
  public:
    // False when the port has no HTTP client
    static bool available();

    // trackState=false: background call (e.g. JWT) does not touch the device state
    static bool get(const std::string &url, std::string &response_buffer, std::string &msgOut, const char* authorization = NULL, bool trackState = true);

    static bool post(const std::string &url, const std::string &payload, std::string &response_buffer, std::string &msgOut, const char* content_type = "application/json", const char* authorization = NULL, bool trackState = true);

  private:
    static bool perform_request(const std::string &url, const char* method, const std::string &payload, std::string &response_buffer, std::string &msgOut, const char* content_type, const char* authorization, bool trackState);
};

#endif
