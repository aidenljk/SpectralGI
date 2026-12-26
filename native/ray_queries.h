#pragma once
// Wire layout shared only with api/RayBatch.java. No pointers, padding or
// compiler-dependent bit fields in the Java-visible part of the protocol.
namespace ray {
constexpr unsigned batchLimit=65536;
enum Command : unsigned { Intersect, ScatterStep, Visibility, Locate };
enum Flag : unsigned { Look=4, Direct=8, Evaluate=16, Reflect=32, Transmit=64, Camera=128, Solar=256 };
enum Event : unsigned { Sky, SurfaceHit, BoundaryHit, Volume, Absorbed, Shadow, MediumId, Miss, Film };
enum Detail : unsigned { Front=1, Delta=2, Reflected=4, Spatial=8, Leaf=16, Displaced=32, Upper=64, Rough=128,
                         Bubble=256 }; // volume only, otherwise the low bit of metal
struct Input {
    F4 origin;                  // w = finite limit, 0 for infinity
    F4 direction;               // w = vacuum wavelength in nm
    unsigned options,seed,medium,outer;
    F4 evaluate;                // user-specified scattering direction
};
struct Output {
    unsigned event,material,medium,outer;
    F4 position;                // w = path distance to event
    F4 geometric;               // w = coverage
    F4 shading;                 // w = GGX alpha
    F4 albedo;                  // w = volume anisotropy, pigment, or foreground source on sky escape
    F4 f0;                      // w = spectral diffuse reflectance
    F4 observer;                // w = gain to event (before emission or scattering)
    F4 radiance;                // emitter/sky, key, emitter/sky pdf, key pdf on escape or finite camera source
    F4 continuation;            // w = scatter weight, excluding segment
    F4 direction;               // w = sampling pdf or delta mass
    F4 light;                   // w = light proposal density
    F4 direct;                  // incident after shadow, f*cos, scatter pdf, distance
    unsigned seed,flags,instance,quad;
    F4 foreground;              // camera-only front transfer: RGB radiance and T
    float area,layer;            // packed SurfaceLayer
    unsigned contact,source;
    F4 response;                // f*cos, reverse pdf, Fresnel, facet count, leaf transmission or molecular fraction, relative index or ordinary pdf
};
static_assert(sizeof(Input)==64 && sizeof(Output)==256,"ray batch layout");
}
