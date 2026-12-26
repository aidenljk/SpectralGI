#pragma once

#include <cerrno>
#include <climits>
#include <cmath>
#include <cstdlib>

namespace sgi::hostOption {
// PowerShell can leave a zero-length entry when restoring a flag. Only
// an explicit numeric zero should disable a default-on estimator.
inline const char* value(const char* name) {
    const char* v=std::getenv(name);
    return v && *v?v:nullptr;
}
inline int integer(const char* name,int fallback) {
    const char* v=value(name);
    if(!v) return fallback;
    char* end;
    errno=0;
    const long n=std::strtol(v,&end,10);
    return end!=v && !*end && errno!=ERANGE && n>=INT_MIN && n<=INT_MAX?int(n):fallback;
}
inline double real(const char* name,double fallback) {
    const char* v=value(name);
    if(!v) return fallback;
    char* end;
    errno=0;
    const double n=std::strtod(v,&end);
    return end!=v && !*end && errno!=ERANGE && std::isfinite(n)?n:fallback;
}
} // namespace sgi::hostOption
