#pragma once
// Bounded work per grid cell. A cell stores a disjoint cut of the spatial
// light tree as sixteen CDF ranges. Selecting one face costs one short
// scan and a conditional binary search. MIS can recover exactly the same
// density from a face id without retracing the tree.

// A local cut has at most sixteen entries. Store exact boundaries
// on the 24-bit random01 grid, preserving at least one draw per slot.
SG float slotEnd(float cdf,float previous,int remaining) {
    constexpr float step=1.f/16777216.f;
    if(!remaining) return 1.f;
    return clampf(floorf(cdf*16777216.f)*step,previous+step,1.f-remaining*step);
}

struct LightCut {
    struct Entry { unsigned node; float priority; };
    // The local proposal falls faster than inverse square. Distant
    // emitters remain covered by both the cut and the global draw.
    // Neither this proxy nor the distance floor changes radiance.
    SG float boundWeight(const LightNode& node,float distance2,float floor2) {
        const float r2=node.center.w;
        const float soft=floor2+fmaxf(0.f,distance2-r2)+.35f*r2;
        return node.power/(soft*sqrtf(soft));
    }
    // Estimate unoccluded incident light separately from the proposal.
    // Reduce the influence of emitters beyond a fourteen-block radius
    // where the missing visibility term is particularly unreliable.
    SG float potential(float power,float distance2,float floor2) {
        return power/((floor2+distance2)*(1.f+distance2*(1.f/196.f)));
    }
    SG float boxDistance2(const LightNode& node,V d) {
        const float scale=sqrtf(node.center.w)*(1.f/1023.f);
        const unsigned b=node.extent;
        const float x=fmaxf(0.f,fabsf(d.x)-float(b&1023u)*scale);
        const float y=fmaxf(0.f,fabsf(d.y)-float((b>>10)&1023u)*scale);
        const float z=fmaxf(0.f,fabsf(d.z)-float(b>>20)*scale);
        return x*x+y*y+z*z;
    }
    SG Entry entry(const LightNode* nodes,unsigned i,V p,float floor2) {
        const LightNode& node=nodes[i];
        if(!node.child) return {i,-1.f};
        const V d=p-color3(node.center);
        const float spread=node.center.w+floor2;
        // A long underground seam can enclose an above-ground receiver
        // in its sphere. Split the range that actually approaches the
        // cell, even when one torch shares a parent with the seam.
        const float distance2=dot3(d,d);
        const float priority=sqrtf(node.power)*spread/(spread+distance2);
        return {i,priority/(floor2+boxDistance2(node,d))};
    }
    SG float build(const LightNode* nodes,V p,float floor2,LightSlot* slots) {
        Entry cut[LIGHT_SLOTS];
        cut[0]={0,1.f};
        // In-place ordered expansion preserves adjacency, so the next
        // slot's first face is the exclusive end. Never prune a subtree.
        for(int n=1;n<LIGHT_SLOTS;n++) {
            int split=0;
            for(int k=1;k<n;k++) if(cut[k].priority>cut[split].priority) split=k;
            const unsigned child=nodes[cut[split].node].child;
            for(int k=n;k>split+1;k--) cut[k]=cut[k-1];
            cut[split]=entry(nodes,child,p,floor2);
            cut[split+1]=entry(nodes,child+1,p,floor2);
        }
        float total=0.f,incident=0.f;
        for(int k=0;k<LIGHT_SLOTS;k++) {
            const LightNode& node=nodes[cut[k].node];
            const V d=p-color3(node.center);
            const float distance2=dot3(d,d);
            cut[k].priority=boundWeight(node,distance2,floor2);
            total+=cut[k].priority;
            incident+=potential(node.power,distance2+.25f*node.center.w,floor2);
        }
        // Reserve a small uniform share for poor power estimates (custom
        // spectra, masks) and strictly increasing single-precision bounds.
        const float scale=.99f/fmaxf(total,1.e-30f);
        float cdf=0.f;
        for(int k=0;k<LIGHT_SLOTS;k++) {
            cdf+=total>0.f?cut[k].priority*scale+.01f/LIGHT_SLOTS:1.f/LIGHT_SLOTS;
            const float edge=slotEnd(cdf,k?slots[k-1].cdf:0.f,LIGHT_SLOTS-1-k);
            slots[k]={nodes[cut[k].node].first,edge};
        }
        return incident;
    }
};

SG float slotProbability(const LightSlot* slots,int k) {
    return slots[k].cdf-(k?slots[k-1].cdf:0.f);
}
// Inclusive ends avoid a sentinel wider than a GPU word. Unsigned
// subtraction wraps only when the interval is the full distribution.
SG unsigned emitterStart(int first) {
    return first?params.emitterCdf[first-1]+1u:0u;
}
SG unsigned emitterMass(int first,int end) {
    return params.emitterCdf[end-1]-emitterStart(first)+1u;
}
SG float globalEmitterProbability(int i) {
    if(!params.emitterCdf || i<0) return 0.f;
    const unsigned mass=emitterMass(i,i+1);
    return mass?float(mass)*(1.f/4294967296.f):1.f;
}
SG int emitterAt(unsigned word,int first,int end) {
    int a=first,b=end-1;
    if(params.groupedLights==LIGHT_INDEXED) {
        const auto range=params.emitterCdf+params.emitterCount+(word>>LIGHT_INDEX_SHIFT);
        a=max(a,int(range[0]));
        b=min(b,int(range[1]));
    }
    while(a<b) {
        const int mid=a+(b-a)/2;
        if(params.emitterCdf[mid]<word) a=mid+1;
        else b=mid;
    }
    return a;
}
SG int globalEmitter(unsigned word) { return emitterAt(word,0,params.emitterCount); }

// Multiply-high maps a word into [0,bound). Reject the surplus input
// values so each integer is represented equally (Lemire, 2019). The
// threshold requires a division only on the slow path.
SG unsigned boundedWord(unsigned& seed,unsigned bound) {
    for(;;) {
        const auto product=static_cast<unsigned long long>(randomWord(seed))*bound;
        const unsigned low=unsigned(product);
        if(low>=bound || low>=(-bound)%bound) return unsigned(product>>32);
    }
}
SG int emitterIndexOf(unsigned instance,unsigned quad) {
    if(!params.emitterHash) return -1;
    unsigned h=hash32(instance*0x9e3779b9u^quad)&params.hashMask;
    for(unsigned probe=0;probe<=params.hashMask;++probe) {
        const unsigned k=params.emitterHash[3*h];
        if(!k) return -1;
        if(k==instance+1u && params.emitterHash[3*h+1]==quad) return int(params.emitterHash[3*h+2])-1;
        h=(h+1)&params.hashMask;
    }
    return -1;
}
SG int lightRangeEnd(const LightSlot* slots,int k) {
    return k+1<LIGHT_SLOTS?int(slots[k+1].index):params.emitterCount;
}
SG float localEmitterProbability(int cell,int index) {
    if(cell<0 || index<0) return 0.f;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    if(params.groupedLights) {
        static_assert(LIGHT_SLOTS==16,"binary search over the spatial cut");
        int k=0;
        #pragma unroll
        for(int step=8;step;step>>=1) if(int(slots[k+step].index)<=index) k+=step;
        const int from=int(slots[k].index),end=lightRangeEnd(slots,k);
        const float conditional=float(emitterMass(index,index+1))/float(emitterMass(from,end));
        return slotProbability(slots,k)*conditional;
    }
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k)
        if(int(slots[k].index)==index) return slotProbability(slots,k);
    return 0.f;
}

// A grouped cut contains sixteen nonempty disjoint ranges, so a
// range's mass fits in one word. Use integer offsets even near 2^32.
SG int sampleLightRange(const LightSlot* slots,int k,unsigned& seed,float& conditional) {
    const int from=int(slots[k].index);
    conditional=1.f;
    if(!params.groupedLights) return from;
    const int end=lightRangeEnd(slots,k);
    if(end==from+1) return from;
    const unsigned mass=emitterMass(from,end);
    const unsigned word=emitterStart(from)+boundedWord(seed,mass);
    const int index=emitterAt(word,from,end);
    conditional=float(emitterMass(index,index+1))/float(mass);
    return index;
}
SG int sampleLocalLight(const LightSlot* slots,float u,unsigned& seed,float& probability) {
    static_assert(LIGHT_SLOTS==16,"binary search over sixteen intervals");
    int k=0;
    #pragma unroll
    for(int step=8;step;step>>=1) if(slots[k+step-1].cdf<=u) k+=step;
    probability=0.f;
    if(slots[k].index==0xffffffffu) return -1;
    float conditional;
    const int i=sampleLightRange(slots,k,seed,conditional);
    probability=slotProbability(slots,k)*conditional;
    return i;
}
