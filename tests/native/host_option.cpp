#include "../../native/host_option.h"
#include <cassert>
#include <cstdio>

int main() {
    using namespace sgi::hostOption;
    constexpr const char* name="SPECTRALGI_TEST_NUMBER";
    auto assign=[&](const char* text) {
#ifdef _WIN32
        int rc=_putenv_s(name,text);
#else
        int rc=setenv(name,text,1);
#endif
        assert(rc==0);
    };
    assign("");
    assert(!value(name) && integer(name,11)==11 && real(name,1.)==1.);
    assign("0");
    assert(value(name) && integer(name,11)==0 && real(name,1.)==0.);
    assign("-6");
    assert(integer(name,1)==-6 && real(name,1.)==-6.);
    assign("0.125");
    assert(integer(name,11)==11 && real(name,1.)==.125);
    assign("1e99");
    assert(integer(name,11)==11 && real(name,0.)>0.);
    assign("123456789012345678901234567890");
    assert(integer(name,1)==1);
    assign("bad");
    assert(integer(name,1)==1 && real(name,2.)==2.);
    assign("1a");
    assert(integer(name,1)==1 && real(name,2.)==2.);
    assign("1e9999");
    assert(real(name,2.)==2.);
    assign("nan");
    assert(real(name,2.)==2.);
    std::puts("PASS empty flags, numeric zero, invalid and out-of-range settings");
}
