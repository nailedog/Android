/**************************************************************************
 *  esp32cam_v3.ino — DriveSafe ESP32-CAM firmware (UDP version)
 *  AI-Thinker ESP32-CAM, Arduino-ESP32 core 3.x
 *
 *  Protocol:
 *    Client sends "HI" UDP datagram to 192.168.4.1:6789
 *    ESP32 captures the client IP and starts streaming JPEG frames
 *    to client_ip:6790, fragmented into chunks.
 *
 *  Each UDP packet:
 *    [0]    magic = 0xAB
 *    [1]    frame_id (rolls over)
 *    [2]    chunk_idx
 *    [3]    total_chunks
 *    [4..5] payload length (little endian, uint16)
 *    [6..7] reserved
 *    [8..]  JPEG bytes (up to 1400)
 *
 *  HTTP /led?state=blink|off  on port 80 (TCP, control only)
 **************************************************************************/

#include "esp_camera.h"
#include <WiFi.h>
#include <WiFiUdp.h>
#include "esp_http_server.h"
#include "esp32-hal-timer.h"

const char* ssid     = "ESP32-CAM-AP";
const char* password = "fiwi@768FU$#Nooo";

// AI-Thinker ESP32-CAM pin map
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

#define BLINK_LED_PIN     4
#define UDP_HELLO_PORT    6789
#define UDP_FRAME_PORT    6790
#define CHUNK_SIZE        1400

volatile bool blinkEnabled = false;
hw_timer_t* blinkTimer = nullptr;
httpd_handle_t control_httpd = nullptr;

WiFiUDP udpHello;
WiFiUDP udpFrame;
IPAddress clientIP;
bool      clientKnown = false;

void IRAM_ATTR onBlink() {
    if (blinkEnabled) digitalWrite(BLINK_LED_PIN, !digitalRead(BLINK_LED_PIN));
    else              digitalWrite(BLINK_LED_PIN, LOW);
}

// --- LED handler (TCP /led) ----------------------------------------------

static esp_err_t led_handler(httpd_req_t* req) {
    char query[16] = {0};
    httpd_req_get_url_query_str(req, query, sizeof(query));
    if      (strstr(query, "blink")) blinkEnabled = true;
    else if (strstr(query, "off"))   { blinkEnabled = false; digitalWrite(BLINK_LED_PIN, LOW); }
    httpd_resp_set_type(req, "text/plain");
    httpd_resp_sendstr(req, blinkEnabled ? "blinking" : "off");
    return ESP_OK;
}

void startControlServer() {
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.lru_purge_enable = true;
    cfg.server_port = 80;
    cfg.ctrl_port = 32768;
    if (httpd_start(&control_httpd, &cfg) == ESP_OK) {
        httpd_uri_t led_uri = {
            .uri = "/led", .method = HTTP_GET,
            .handler = led_handler, .user_ctx = nullptr
        };
        httpd_register_uri_handler(control_httpd, &led_uri);
    }
}

// --- Setup ----------------------------------------------------------------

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
    cfg.frame_size   = FRAMESIZE_QVGA;
    cfg.jpeg_quality = 12;
    cfg.fb_count     = 2;
    cfg.fb_location  = CAMERA_FB_IN_PSRAM;
    cfg.grab_mode    = CAMERA_GRAB_LATEST;

    if (esp_camera_init(&cfg) != ESP_OK) {
        Serial.println("Camera init failed"); while (true) { delay(1000); }
    }

    blinkTimer = timerBegin(1'000'000);
    timerAttachInterrupt(blinkTimer, &onBlink);
    timerAlarm(blinkTimer, 50'000, true, 0);

    WiFi.softAP(ssid, password, 1, true, 1);
    WiFi.setSleep(false);

    Serial.printf("AP IP: %s\n", WiFi.softAPIP().toString().c_str());

    udpHello.begin(UDP_HELLO_PORT);
    startControlServer();

    Serial.println("Ready. Waiting for HI on UDP:6789");
}

// --- Main loop: hello discovery + UDP JPEG streaming ----------------------

uint8_t frameId = 0;

void loop() {
    // Check for HELLO from client (any datagram on 6789 → register that IP)
    int packet = udpHello.parsePacket();
    if (packet > 0) {
        clientIP = udpHello.remoteIP();
        clientKnown = true;
        char buf[16];
        udpHello.read(buf, sizeof(buf) - 1);
        Serial.printf("Client: %s\n", clientIP.toString().c_str());
    }

    if (!clientKnown) { delay(50); return; }

    camera_fb_t* fb = esp_camera_fb_get();
    if (!fb) { delay(5); return; }

    size_t total_len = fb->len;
    uint8_t total_chunks = (total_len + CHUNK_SIZE - 1) / CHUNK_SIZE;
    if (total_chunks > 255) total_chunks = 255; // safety

    for (uint8_t i = 0; i < total_chunks; i++) {
        size_t offset = (size_t)i * CHUNK_SIZE;
        size_t len = (total_len - offset > CHUNK_SIZE) ? CHUNK_SIZE : (total_len - offset);

        uint8_t header[8];
        header[0] = 0xAB;
        header[1] = frameId;
        header[2] = i;
        header[3] = total_chunks;
        header[4] = (uint8_t)(len & 0xFF);
        header[5] = (uint8_t)((len >> 8) & 0xFF);
        header[6] = 0;
        header[7] = 0;

        udpFrame.beginPacket(clientIP, UDP_FRAME_PORT);
        udpFrame.write(header, 8);
        udpFrame.write(fb->buf + offset, len);
        udpFrame.endPacket();

        // Tiny pause between chunks → less packet loss on receiver
        delayMicroseconds(200);
    }

    esp_camera_fb_return(fb);
    frameId++;
    // Yield so WiFi/IDLE tasks can run; tunes effective FPS too
    delay(1);
}
