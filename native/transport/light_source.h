#pragma once
// Positions are unoffset surface samples, directions always point to the light.
enum SpectralSource { KeySource, EnvironmentSource, LampSource };
struct EmitterSite { V point,normal; };
