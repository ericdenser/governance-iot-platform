#include "HttpService.h"
#include "AppState.h"
#include "gov_rt.h"

static const char *TAG = "HttpService";

static void on_body(const char* data, size_t len, void* ctx) {
    static_cast<std::string*>(ctx)->append(data, len);
}

bool HttpService::available() { return gov::port().http_request != nullptr; }

bool HttpService::get(const std::string &url, std::string &response_buffer, std::string &msgOut, const char* authorization, bool trackState) {
    return perform_request(url, "GET", "", response_buffer, msgOut, NULL, authorization, trackState);
}

bool HttpService::post(const std::string &url, const std::string &payload, std::string &response_buffer, std::string &msgOut, const char* content_type, const char* authorization, bool trackState) {
    return perform_request(url, "POST", payload, response_buffer, msgOut, content_type, authorization, trackState);
}

bool HttpService::perform_request(const std::string &url, const char* method, const std::string &payload, std::string &response_buffer, std::string &msgOut, const char* content_type, const char* authorization, bool trackState) {

    response_buffer.clear();

    if (!available()) {
        msgOut = "Hardware sem cliente HTTP";
        GLOGE(TAG, "%s", msgOut.c_str());
        AppState::setError(ErrorCode::HTTP_INIT_FAIL, msgOut, {TAG, "perform_request"});
        return false;
    }

    if (trackState) AppState::transition(DeviceState::HTTP_INIT, {TAG, "perform_request"});

    gov_http_request_t req = {};
    req.method        = method;
    req.url           = url.c_str();
    req.content_type  = content_type;
    req.authorization = authorization;
    req.body          = payload.c_str();
    req.body_len      = payload.length();
    req.timeout_ms    = 10000;

    int  status  = 0;
    char err[96] = "";
    bool sent = gov::port().http_request(&req, on_body, &response_buffer, &status, err, sizeof(err));
    if (trackState) AppState::transition(DeviceState::HTTP_REQUEST, {TAG, "perform_request"});

    if (!sent) {
        msgOut = "Falha no request HTTP: " + std::string(err);
        GLOGE(TAG, "%s", msgOut.c_str());
        AppState::setError(ErrorCode::HTTP_REQUEST_FAIL, msgOut, {TAG, "perform_request"});
        return false;
    }

    if (status >= 200 && status < 300) {
        msgOut = "Request Successful (Code: " + std::to_string(status) + ")";
        GLOGI(TAG, "%s", msgOut.c_str());
        return true;
    }

    msgOut = "HTTP Code: " + std::to_string(status);
    GLOGE(TAG, "%s", msgOut.c_str());
    GLOGE(TAG, "Corpo do Erro retornado pela API: %s", response_buffer.c_str());
    AppState::setError(ErrorCode::HTTP_REQUEST_FAIL, msgOut, {TAG, "perform_request"});
    return false;
}
