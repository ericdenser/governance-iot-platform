#pragma once

#include <stddef.h>
#include <stdint.h>
#include "gov_port.h"

// Circular buffer of records in a flash region, 512-byte slots, oldest dropped when full.
// A record is valid only once its magic is written (last), so a power cut loses at most that record.
class FlashRing {
public:
    static constexpr size_t SLOT     = 512;
    static constexpr size_t HEADER   = 28;
    static constexpr size_t MAX_DATA = SLOT - HEADER;

    struct Meta {
        int64_t  taken_us;    // uptime of the reading (meaningful only within its boot)
        uint32_t boot;        // boot the reading was taken in
        bool     has_time;    // encoded with a valid wall clock
    };

    // Scans the region and resumes where the last boot stopped; false if the region is unusable
    bool attach(const gov_flash_store_t* store);

    bool push(const uint8_t* data, size_t len, const Meta& meta);
    // Oldest unsent record; corrupt or torn slots are skipped and counted as dropped
    bool peek(uint8_t* out, size_t* len, uint32_t* seq, Meta* meta);
    // Marks the oldest record sent, only if it is still the one that was peeked
    void pop(uint32_t seq);

    size_t   count() const { return (size_t)(head_ - tail_); }
    size_t   capacity() const { return slots_; }
    uint32_t dropped() const { return dropped_; }

private:
    const gov_flash_store_t* st_ = nullptr;
    size_t   slots_ = 0;
    size_t   per_sector_ = 0;
    uint32_t head_ = 1;       // seq of the next record written
    uint32_t tail_ = 1;       // seq of the oldest unsent record
    uint32_t dropped_ = 0;

    size_t offset(uint32_t seq) const { return ((seq - 1) % slots_) * SLOT; }
    bool   blank(size_t off) const;
    bool   read_header(size_t off, uint8_t* h) const;
};
