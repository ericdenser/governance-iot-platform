#include "FlashRing.h"

#include <string.h>

// Slot layout (little endian):
//  0 magic u32 (written last) | 4 seq u32 | 8 len u16 | 10 flags u8 | 11 sent u8 (0xFF = not sent)
// 12 taken_us i64 | 20 boot u32 | 24 crc32 u32 | 28 data
static const uint32_t MAGIC     = 0x544C4D47;   // "GMLT"
static const uint8_t  HAS_TIME  = 0x01;
static const uint8_t  NOT_SENT  = 0xFF;

static uint32_t crc32(uint32_t crc, const uint8_t* p, size_t n) {
    crc = ~crc;
    while (n--) {
        crc ^= *p++;
        for (int k = 0; k < 8; k++) crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}

// Everything but the magic, the sent flag and the crc itself
static uint32_t record_crc(const uint8_t* h, const uint8_t* data, size_t len) {
    uint32_t c = crc32(0, h + 4, 7);
    c = crc32(c, h + 12, 12);
    return crc32(c, data, len);
}

template <typename T> static T get(const uint8_t* p) { T v; memcpy(&v, p, sizeof(T)); return v; }
template <typename T> static void put(uint8_t* p, T v) { memcpy(p, &v, sizeof(T)); }

bool FlashRing::read_header(size_t off, uint8_t* h) const {
    return st_->read(off, h, HEADER);
}

bool FlashRing::blank(size_t off) const {
    uint8_t buf[64];
    for (size_t at = 0; at < SLOT; at += sizeof(buf)) {
        if (!st_->read(off + at, buf, sizeof(buf))) return false;
        for (uint8_t b : buf) if (b != 0xFF) return false;
    }
    return true;
}

bool FlashRing::attach(const gov_flash_store_t* store) {
    if (store == nullptr || store->sector_size < SLOT || store->sector_size % SLOT != 0 ||
        store->size < store->sector_size * 2 || store->size % store->sector_size != 0) {
        return false;
    }
    st_ = store;
    per_sector_ = store->sector_size / SLOT;
    slots_ = store->size / SLOT;
    dropped_ = 0;

    uint32_t max_seq = 0, min_unsent = 0;
    uint8_t h[HEADER];
    for (size_t i = 0; i < slots_; i++) {
        if (!read_header(i * SLOT, h)) return false;
        if (get<uint32_t>(h) != MAGIC || get<uint16_t>(h + 8) > MAX_DATA) continue;
        uint32_t seq = get<uint32_t>(h + 4);
        if (seq == 0 || (seq - 1) % slots_ != i) continue;
        if (seq > max_seq) max_seq = seq;
        if (h[11] == NOT_SENT && (min_unsent == 0 || seq < min_unsent)) min_unsent = seq;
    }
    head_ = max_seq + 1;
    // an unsent reading older than a full lap is gone (its slot was reused)
    if (min_unsent != 0 && head_ - min_unsent > slots_) min_unsent = head_ - (uint32_t)slots_;
    tail_ = min_unsent != 0 ? min_unsent : head_;
    return true;
}

bool FlashRing::push(const uint8_t* data, size_t len, const Meta& meta) {
    if (st_ == nullptr || len > MAX_DATA) return false;

    // a slot left dirty by a cut write is skipped; a new sector is erased first
    for (size_t tries = 0; tries <= per_sector_; tries++) {
        size_t off = offset(head_);
        if ((off / SLOT) % per_sector_ == 0) {
            if (!st_->erase_sector(off)) return false;
            // the erased sector held the oldest lap: anything unsent there is dropped
            int64_t keep_from = (int64_t)head_ - (int64_t)slots_ + (int64_t)per_sector_;
            if (keep_from > (int64_t)tail_) {
                dropped_ += (uint32_t)(keep_from - (int64_t)tail_);
                tail_ = (uint32_t)keep_from;
            }
            break;
        }
        if (blank(off)) break;
        if (tail_ == head_) tail_++;
        head_++;
    }

    size_t off = offset(head_);
    uint8_t rec[SLOT];
    memset(rec, 0xFF, sizeof(rec));
    put<uint32_t>(rec + 4, head_);
    put<uint16_t>(rec + 8, (uint16_t)len);
    rec[10] = meta.has_time ? HAS_TIME : 0;
    put<int64_t>(rec + 12, meta.taken_us);
    put<uint32_t>(rec + 20, meta.boot);
    memcpy(rec + HEADER, data, len);
    put<uint32_t>(rec + 24, record_crc(rec, data, len));
    if (!st_->write(off + 4, rec + 4, HEADER - 4 + len)) return false;
    uint32_t magic = MAGIC;
    if (!st_->write(off, &magic, 4)) return false;
    head_++;
    return true;
}

bool FlashRing::peek(uint8_t* out, size_t* len, uint32_t* seq, Meta* meta) {
    if (st_ == nullptr) return false;
    uint8_t h[HEADER];
    while (tail_ < head_) {
        size_t off = offset(tail_);
        if (read_header(off, h) && get<uint32_t>(h) == MAGIC && get<uint32_t>(h + 4) == tail_ &&
            h[11] == NOT_SENT) {
            size_t n = get<uint16_t>(h + 8);
            if (n <= MAX_DATA && st_->read(off + HEADER, out, n) && record_crc(h, out, n) == get<uint32_t>(h + 24)) {
                *len = n;
                *seq = tail_;
                meta->taken_us = get<int64_t>(h + 12);
                meta->boot     = get<uint32_t>(h + 20);
                meta->has_time = (h[10] & HAS_TIME) != 0;
                return true;
            }
        }
        tail_++;
        dropped_++;
    }
    return false;
}

void FlashRing::pop(uint32_t seq) {
    if (st_ == nullptr || seq != tail_ || tail_ == head_) return;
    uint8_t sent = 0x00;
    st_->write(offset(seq) + 11, &sent, 1);
    tail_++;
}
