#pragma once
#include "../spectrum.cuh"
#include "detector.h"
#include "photon_order.h"
#include <algorithm>
#include <stdexcept>
#include <vector>

// Host side only. A whole photon pass shares a single packet. With
// dispersion even a million pixels can then have just one hero sample.
// The alias slot order is arbitrary, so stratifying the raw uniform
// coordinate alone leaves a frame-wide colour cast.
namespace offline {
class PhotonPackets {
    struct Span { unsigned end,offset; };
    std::vector<Span> spans;
    bool intact;

    // Without dispersive termination, all four lanes reach the film.
    // Reverse the high digits so a 2^k prefix visits one intact block
    // of complementary groups. The other 12 bits choose a rotation and
    // a ticket within the group. XOR only permutes those low digits.
    static unsigned fullTicket(unsigned rank) {
        const unsigned group=detector::reverse(rank>>12)>>20;
        const unsigned local=(rank^hash32(group))&4095u;
        return (unsigned(photonOrder[group])<<10)|((local&3u)<<22)|(local>>2);
    }

    static std::vector<Span> build(const F4* proposal) {
        struct Piece { unsigned start,length,band; float response; };
        std::vector<Piece> parts;
        parts.reserve(4096);
        for(unsigned lane=0;lane<4;++lane) for(unsigned slot=0;slot<512;++slot) {
            const unsigned cut=proposal?unsigned(proposal[slot].x):packetAliases[slot]&65535u;
            const unsigned base=(lane<<22)|(slot<<13);
            auto add=[&](unsigned start,unsigned length) {
                if(!length) return;
                const float u=float(start+length/2)*(1.f/16777216.f);
                auto w=proposal?weightedPacket(u,proposal):balancedPacket(u);
                terminateSecondary(w);
                const V rgb=spectrumToRgb(sp(1.f),w);
                // Traverse adjacent 4 nm bands in opposite orders of
                // white response. Include the rule-dependent PDF even
                // for two heroes from the same wavelength interval.
                const unsigned band=unsigned(w.l[0])/4;
                const float value=rgb.x+rgb.y+rgb.z;
                parts.push_back({start,length,band,band&1u?-value:value});
            };
            add(base,cut);
            add(base+cut,8192-cut);
        }
        std::stable_sort(parts.begin(),parts.end(),[](const Piece& a,const Piece& b) {
            return a.band!=b.band?a.band<b.band:a.response<b.response;
        });
        // Permute intact integer intervals. Adding the offset modulo
        // 2^32 recovers the input to the original packet sampler, so
        // the probability, jitter and PDF of every ticket are unchanged.
        std::vector<Span> result;
        result.reserve(parts.size());
        unsigned end=0;
        for(auto p:parts) {
            const unsigned delta=p.start-end;
            end+=p.length;
            result.push_back({end,delta});
        }
        if(end!=1u<<24) throw std::logic_error("incomplete wavelength permutation");
        return result;
    }

public:
    explicit PhotonPackets(const F4* proposal=nullptr,bool dispersive=true)
        :intact(!dispersive && !proposal) {
        if(proposal) spans=build(proposal);
    }
    unsigned ticket(unsigned rank) const {
        if(intact) return fullTicket(rank);
        static const auto standard=build(nullptr);
        const auto& table=spans.empty()?standard:spans;
        auto it=std::upper_bound(table.begin(),table.end(),rank,
            [](unsigned i,const Span& span) { return i<span.end; });
        return rank+it->offset;
    }
    float sample(unsigned seed,unsigned iteration,bool stratified) const {
        // A random cyclic shift of a base-2 radical inverse. Every prefix
        // of 2^k passes visits every k-bit stratum once. Restart with a
        // new shift after exhausting all 24 bits, also on a resumed job.
        const unsigned shift=hash32((seed^0x51ed270bu)+0x9e3779b9u*(iteration>>24));
        const unsigned rank=(shift+detector::reverse(iteration&0xffffffu))>>8;
        // The diagnostic visible proposal is already in spectral order.
        return float(stratified && spans.empty()?rank:ticket(rank))*(1.f/16777216.f);
    }
};
} // namespace offline
