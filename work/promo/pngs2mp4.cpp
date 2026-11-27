// PNG frame sequence -> H.264 MP4 with Windows' own Media Foundation encoder (no ffmpeg on this machine).
// pngs2mp4 <frame pattern with %05d> <first> <count> <fps> <megabits per second> <out.mp4>
#define WINVER 0x0A00
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <wincodec.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mferror.h>
#include <codecapi.h>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#define CHECK(x) do { HRESULT hr_=(x); if (FAILED(hr_)) { std::fprintf(stderr, "%s failed: 0x%08lx (line %d)\n", #x, (unsigned long)hr_, __LINE__); return 1; } } while (0)

static bool loadPng(IWICImagingFactory* wic, const std::wstring& file, std::vector<BYTE>& bgra, UINT& w, UINT& h) {
    IWICBitmapDecoder* dec = nullptr; IWICBitmapFrameDecode* frame = nullptr; IWICFormatConverter* conv = nullptr;
    bool ok = false;
    if (SUCCEEDED(wic->CreateDecoderFromFilename(file.c_str(), nullptr, GENERIC_READ, WICDecodeMetadataCacheOnDemand, &dec)) &&
        SUCCEEDED(dec->GetFrame(0, &frame)) && SUCCEEDED(wic->CreateFormatConverter(&conv)) &&
        SUCCEEDED(conv->Initialize(frame, GUID_WICPixelFormat32bppBGRA, WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom)) &&
        SUCCEEDED(conv->GetSize(&w, &h))) {
        bgra.resize(size_t(w) * h * 4);
        ok = SUCCEEDED(conv->CopyPixels(nullptr, w * 4, UINT(bgra.size()), bgra.data()));
    }
    if (conv) conv->Release(); if (frame) frame->Release(); if (dec) dec->Release();
    return ok;
}

int wmain(int argc, wchar_t** argv) {
    if (argc < 7) { std::fprintf(stderr, "usage: pngs2mp4 <pattern %%05d> <first> <count> <fps> <Mbps> <out.mp4>\n"); return 2; }
    const wchar_t* pattern = argv[1];
    const int first = _wtoi(argv[2]), count = _wtoi(argv[3]), fps = _wtoi(argv[4]), mbps = _wtoi(argv[5]);
    CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
    CHECK(MFStartup(MF_VERSION));
    IWICImagingFactory* wic = nullptr;
    CHECK(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&wic)));
    wchar_t name[1024];
    std::vector<BYTE> pixels; UINT w = 0, h = 0;
    swprintf(name, 1024, pattern, first);
    if (!loadPng(wic, name, pixels, w, h)) { std::fwprintf(stderr, L"cannot read %ls\n", name); return 1; }
    IMFAttributes* attrs = nullptr;
    CHECK(MFCreateAttributes(&attrs, 1));
    CHECK(attrs->SetUINT32(MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, TRUE));
    IMFSinkWriter* writer = nullptr;
    CHECK(MFCreateSinkWriterFromURL(argv[6], nullptr, attrs, &writer));
    IMFMediaType* out = nullptr; CHECK(MFCreateMediaType(&out));
    CHECK(out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
    CHECK(out->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264));
    CHECK(out->SetUINT32(MF_MT_AVG_BITRATE, UINT32(mbps) * 1000000u));
    CHECK(out->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
    CHECK(out->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High));
    CHECK(MFSetAttributeSize(out, MF_MT_FRAME_SIZE, w, h));
    CHECK(MFSetAttributeRatio(out, MF_MT_FRAME_RATE, fps, 1));
    CHECK(MFSetAttributeRatio(out, MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
    DWORD stream = 0;
    CHECK(writer->AddStream(out, &stream));
    IMFMediaType* in = nullptr; CHECK(MFCreateMediaType(&in));
    CHECK(in->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
    CHECK(in->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_RGB32));
    CHECK(in->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
    CHECK(in->SetUINT32(MF_MT_DEFAULT_STRIDE, w * 4));          // top row first
    CHECK(MFSetAttributeSize(in, MF_MT_FRAME_SIZE, w, h));
    CHECK(MFSetAttributeRatio(in, MF_MT_FRAME_RATE, fps, 1));
    CHECK(MFSetAttributeRatio(in, MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
    CHECK(writer->SetInputMediaType(stream, in, nullptr));
    CHECK(writer->BeginWriting());
    const LONGLONG duration = 10000000LL / fps;
    for (int i = 0; i < count; ++i) {
        if (i > 0) {
            swprintf(name, 1024, pattern, first + i);
            UINT w2, h2;
            if (!loadPng(wic, name, pixels, w2, h2) || w2 != w || h2 != h) { std::fwprintf(stderr, L"cannot read %ls (or size changed)\n", name); return 1; }
        }
        IMFMediaBuffer* buffer = nullptr;
        CHECK(MFCreateMemoryBuffer(DWORD(pixels.size()), &buffer));
        BYTE* data = nullptr;
        CHECK(buffer->Lock(&data, nullptr, nullptr));
        std::memcpy(data, pixels.data(), pixels.size());
        CHECK(buffer->Unlock());
        CHECK(buffer->SetCurrentLength(DWORD(pixels.size())));
        IMFSample* sample = nullptr;
        CHECK(MFCreateSample(&sample));
        CHECK(sample->AddBuffer(buffer));
        CHECK(sample->SetSampleTime(duration * i));
        CHECK(sample->SetSampleDuration(duration));
        CHECK(writer->WriteSample(stream, sample));
        sample->Release(); buffer->Release();
        if (i % 24 == 0) std::fprintf(stderr, "frame %d/%d\n", i, count);
    }
    CHECK(writer->Finalize());
    writer->Release(); out->Release(); in->Release(); attrs->Release(); wic->Release();
    MFShutdown(); CoUninitialize();
    std::fprintf(stderr, "wrote %d frames %ux%u at %d fps\n", count, w, h, fps);
    return 0;
}
