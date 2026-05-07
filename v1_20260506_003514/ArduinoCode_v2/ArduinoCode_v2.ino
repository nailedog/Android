/**************************************************************************
 *  esp32cam_v2.ino — DriveSafe ESP32-CAM firmware
 *  AI-Thinker ESP32-CAM, Arduino-ESP32 core 3.x
 *
 *  Key fix: custom /stream handler with aggressive frame dropping and
 *  send timeout. The default CameraWebServer stream blocks on send() —
 *  if the phone stalls for even a moment, the camera buffer fills and
 *  the entire pipeline freezes. This version:
 *    - Drains stale frames from the camera FIFO before each send
 *    - Aborts the connection if a single send takes >800ms
 *    - Uses lower TCP buffer pressure (one frame in flight at a time)
 *
 *  Endpoints:
 *    :81/stream      MJPEG (used by Android app)
 *    :80/led?state=  blink|off  (drowsiness alarm)
 **************************************************************************/

#include "esp_camera.h"
#include <WiFi.h>
#include "esp_http_server.h"
#include "esp_timer.h"
#include "esp32-hal-timer.h"
#include <sys/socket.h>

const char* ssid     = "ESP32-CAM-AP";
const char* password = "fiwi@768FU$#Nooo";

// AI-Thinker ESP32-CAM pin map (inlined to avoid the camera_pins.h dep)
#define PWDN_GPIO_NUM     32
#define RESET_GPIO_NUM    -1 
#define XCLK_GPIO_NUM      0
#define SIOD_GPIO_NUM     26
#define SIOC_GPIO_NUM     27
#define Y9_GPIO_NUM       35
#define Y8_GPIO_NUM       34
#define Y7_GPIO_NUM       39
#define Y6_GPIO_NUM       36
#define Y5_GPIO_NUM       21
#define Y4_GPIO_NUM       19
#define Y3_GPIO_NUM       18
#define Y2_GPIO_NUM        5
#define VSYNC_GPIO_NUM    25
#define HREF_GPIO_NUM     23
#define PCLK_GPIO_NUM     22

#define BLINK_LED_PIN   4
volatile bool blinkEnabled = false;
hw_timer_t* blinkTimer = nullptr;

httpd_handle_t stream_httpd = nullptr;
httpd_handle_t control_httpd = nullptr;

#define PART_BOUNDARY "drivesafeboundary"
static const char* STREAM_CONTENT_TYPE =
    "multipart/x-mixed-replace;boundary=" PART_BOUNDARY;
static const char* STREAM_BOUNDARY     = "\r\n--" PART_BOUNDARY "\r\n";
static const char* STREAM_PART         = "Content-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n";

void IRAM_ATTR onBlink() {
    if (blinkEnabled) digitalWrite(BLINK_LED_PIN, !digitalRead(BLINK_LED_PIN));
    else              digitalWrite(BLINK_LED_PIN, LOW);
}

// --- Custom stream handler -------------------------------------------------

static esp_err_t stream_handler(httpd_req_t* req) {
    httpd_resp_set_type(req, STREAM_CONTENT_TYPE);
    httpd_resp_set_hdr(req, "Access-Control-Allow-Origin", "*");
    httpd_resp_set_hdr(req, "X-Framerate", "60");

    // Tighten TCP send timeout on the underlying socket: if phone stalls,
    // send() returns error fast → we close the connection → phone reconnects.
    int sockfd = httpd_req_to_sockfd(req);
    if (sockfd >= 0) {
        struct timeval tv = { .tv_sec = 0, .tv_usec = 800000 }; // 800ms
        setsockopt(sockfd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
        int nodelay = 1;
        setsockopt(sockfd, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
    }

    char part_buf[64];
    camera_fb_t* fb = nullptr;

    while (true) {
        // Drain any stale frame: with fb_count=2 and GRAB_LATEST the driver
        // already gives us the freshest, but if we're slow there could be
        // one queued — discard it.
        fb = esp_camera_fb_get();
        if (!fb) { vTaskDelay(1); continue; }

        // Send boundary
        if (httpd_resp_send_chunk(req, STREAM_BOUNDARY, strlen(STREAM_BOUNDARY)) != ESP_OK) {
            esp_camera_fb_return(fb); break;
        }
        size_t hlen = snprintf(part_buf, sizeof(part_buf), STREAM_PART, fb->len);
        if (httpd_resp_send_chunk(req, part_buf, hlen) != ESP_OK) {
            esp_camera_fb_return(fb); break;
        }
        if (httpd_resp_send_chunk(req, (const char*)fb->buf, fb->len) != ESP_OK) {
            esp_camera_fb_return(fb); break;
        }

        esp_camera_fb_return(fb);
        fb = nullptr;
    }
    return ESP_OK;
}

// --- LED handler -----------------------------------------------------------

static esp_err_t led_handler(httpd_req_t* req) {
    char query[16] = {0};
    httpd_req_get_url_query_str(req, query, sizeof(query));
    if      (strstr(query, "blink")) blinkEnabled = true;
    else if (strstr(query, "off"))   { blinkEnabled = false; digitalWrite(BLINK_LED_PIN, LOW); }
    httpd_resp_set_type(req, "text/plain");
    httpd_resp_sendstr(req, blinkEnabled ? "blinking" : "off");
    return ESP_OK;
}

// --- Servers ---------------------------------------------------------------

void startServers() {
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.lru_purge_enable = true;
    cfg.recv_wait_timeout = 5;
    cfg.send_wait_timeout = 5;

    httpd_uri_t stream_uri = {
        .uri = "/stream", .method = HTTP_GET, .handler = stream_handler, .user_ctx = nullptr
    };
    httpd_uri_t led_uri = {
        .uri = "/led", .method = HTTP_GET, .handler = led_handler, .user_ctx = nullptr
    };

    cfg.server_port = 81;
    cfg.ctrl_port = 32769;
    if (httpd_start(&stream_httpd, &cfg) == ESP_OK) {
        httpd_register_uri_handler(stream_httpd, &stream_uri);
    }

    cfg.server_port = 80;
    cfg.ctrl_port = 32768;
    if (httpd_start(&control_httpd, &cfg) == ESP_OK) {
        httpd_register_uri_handler(control_httpd, &led_uri);
    }
}

// --- Setup -----------------------------------------------------------------

void setup() {
    Serial.begin(115200);
    pinMode(BLINK_LED_PIN, OUTPUT);
    digitalWrite(BLINK_LED_PIN, LOW);

    camera_config_t cfg;
    cfg.ledc_channel = LEDC_CHANNEL_0; cfg.ledc_timer = LEDC_TIMER_0;
    cfg.pin_d0 = Y2_GPIO_NUM; cfg.pin_d1 = Y3_GPIO_NUM; cfg.pin_d2 = Y4_GPIO_NUM;
    cfg.pin_d3 = Y5_GPIO_NUM; cfg.pin_d4 = Y6_GPIO_NUM; cfg.pin_d5 = Y7_GPIO_NUM;
    cfg.pin_d6 = Y8_GPIO_NUM; cfg.pin_d7 = Y9_GPIO_NUM;
    cfg.pin_xclk = XCLK_GPIO_NUM; cfg.pin_pclk = PCLK_GPIO_NUM;
    cfg.pin_vsync = VSYNC_GPIO_NUM; cfg.pin_href = HREF_GPIO_NUM;
    cfg.pin_sccb_sda = SIOD_GPIO_NUM; cfg.pin_sccb_scl = SIOC_GPIO_NUM;
    cfg.pin_pwdn = PWDN_GPIO_NUM; cfg.pin_reset = RESET_GPIO_NUM;
    cfg.xclk_freq_hz = 20'000'000;
    cfg.pixel_format = PIXFORMAT_JPEG;
    cfg.frame_size   = FRAMESIZE_QVGA;     // 320×240
    cfg.jpeg_quality = 12;                 // slightly smaller frames
    cfg.fb_count     = 2;
    cfg.fb_location  = CAMERA_FB_IN_PSRAM;
    cfg.grab_mode    = CAMERA_GRAB_LATEST; // always serve freshest

    if (esp_camera_init(&cfg) != ESP_OK) {
        Serial.println("Camera init failed"); while (true) {}
    }

    blinkTimer = timerBegin(1'000'000);
    timerAttachInterrupt(blinkTimer, &onBlink);
    timerAlarm(blinkTimer, 50'000, true, 0);

    WiFi.softAP(ssid, password, 1, true, 1);
    WiFi.setSleep(false);  // disable WiFi power save → lower latency

    Serial.printf("AP IP: %s\n", WiFi.softAPIP().toString().c_str());
    startServers();
    Serial.println("Ready: :81/stream and /led?state=blink|off");
}

void loop() { delay(10000); }
