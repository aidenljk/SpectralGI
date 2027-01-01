#pragma once
#include <algorithm>
#include <memory>
#include <new>
#include <stdexcept>
#include <vector>
#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#endif

namespace materialPage {
// Contiguous host storage for the page table and texels. The live pool
// has a fixed maximum. A promotion should never move a whole atlas.
// Reserve address space up front on Windows and commit only the pages
// the renderer actually writes. Ordinary palettes keep the vector path.
class Words {
    std::vector<unsigned> plain;
#ifdef _WIN32
    struct Release {
        void operator()(unsigned* p) const { VirtualFree(p,0,MEM_RELEASE); }
    };
    std::unique_ptr<unsigned,Release> range;
    size_t used{},limit{};
#endif
public:
    unsigned* data() {
#ifdef _WIN32
        if(range) return range.get();
#endif
        return plain.data();
    }
    const unsigned* data() const {
#ifdef _WIN32
        if(range) return range.get();
#endif
        return plain.data();
    }
    unsigned& operator[](size_t i) { return data()[i]; }
    unsigned operator[](size_t i) const { return data()[i]; }
    unsigned* begin() { return data(); }
    unsigned* end() { return data()+size(); }
    size_t size() const {
#ifdef _WIN32
        if(range) return used;
#endif
        return plain.size();
    }
    size_t capacity() const {
#ifdef _WIN32
        if(range) return limit;
#endif
        return plain.capacity();
    }
    void reserve(size_t count) {
        if(count<=capacity()) return;
        if(count>=(1u<<30)) throw std::length_error("material reservation too large");
        // The renderer can explicitly request a rectangle outside the
        // normal slot plan. Preserve the contents on that fallback.
        plain.reserve(count);
#ifdef _WIN32
        if(range) {
            plain.assign(data(),data()+used);
            range.reset();
        }
#endif
    }
    void resize(size_t count) {
        if(count>=(1u<<30)) throw std::length_error("material plane too large");
#ifdef _WIN32
        if(range) {
            if(count<used) throw std::logic_error("material palette cannot shrink");
            if(count<=limit) {
                // Commit only the suffix. Windows rounds the start down to a
                // page boundary and preserves the already committed prefix.
                if(count>used && !VirtualAlloc(data()+used,(count-used)*sizeof(unsigned),MEM_COMMIT,PAGE_READWRITE))
                    throw std::bad_alloc();
                used=count;
                return;
            }
            reserve(count);
        }
#endif
        plain.resize(count);
    }
    void initialize(size_t count,size_t tail) {
        if(size()!=0 || capacity()!=0) throw std::logic_error("material palette already initialized");
        if(tail && count<(1u<<30) && tail<(1u<<30)-count) {
#ifdef _WIN32
            limit=count+tail;
            range.reset(static_cast<unsigned*>(VirtualAlloc(nullptr,limit*sizeof(unsigned),MEM_RESERVE,PAGE_READWRITE)));
#else
            try { plain.reserve(count+tail); }
            catch(const std::bad_alloc&) { /* Use incremental growth. */ }
#endif
        }
        resize(count);
    }
};
} // namespace materialPage
