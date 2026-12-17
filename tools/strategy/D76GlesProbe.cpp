// Link with EGL and GLESv2 from your native ES 3 driver (ANGLE/Mesa).
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

static std::string read(const char* fn) {
    std::ifstream f(fn,std::ios::binary);
    if (!f) {std::perror(fn);std::exit(1);}
    return {std::istreambuf_iterator<char>(f),std::istreambuf_iterator<char>()};
}
static GLuint compile(GLenum type,const char* src) {
    auto sh=glCreateShader(type);glShaderSource(sh,1,&src,nullptr);glCompileShader(sh);
    GLint ok=0;glGetShaderiv(sh,GL_COMPILE_STATUS,&ok);
    if (!ok) {char msg[16384]{};glGetShaderInfoLog(sh,sizeof msg,nullptr,msg);std::fprintf(stderr,"%s\n",msg);std::exit(1);}
    return sh;
}

int main(int argc,char**argv) {
    assert(argc==4); // production GLSL, fixture.f32, output-prefix
    auto display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
    EGLint a,b,n;assert(eglInitialize(display,&a,&b));assert(eglBindAPI(EGL_OPENGL_ES_API));
    EGLint attrs[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,0x0040,EGL_NONE};
    EGLConfig config;assert(eglChooseConfig(display,attrs,&config,1,&n)&&n>0);
    EGLint ca[]={EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE}, sa[]={EGL_WIDTH,1,EGL_HEIGHT,1,EGL_NONE};
    auto context=eglCreateContext(display,config,EGL_NO_CONTEXT,ca);
    auto surface=eglCreatePbufferSurface(display,config,sa);
    assert(eglMakeCurrent(display,surface,surface,context));
    std::fprintf(stderr,"GLES renderer: %s; %s\n", glGetString(GL_RENDERER),glGetString(GL_VERSION));
    auto prog=glCreateProgram();auto frag=read(argv[1]);
    glAttachShader(prog,compile(GL_VERTEX_SHADER,R"(#version 300 es
precision highp float;
out vec2 vUv;
void main() {
 vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);
 vUv=p;gl_Position=vec4(p*2.-1.,0,1);
}
)"));
    glAttachShader(prog,compile(GL_FRAGMENT_SHADER,frag.c_str()));
    glLinkProgram(prog);GLint ok=0;glGetProgramiv(prog,GL_LINK_STATUS,&ok);
    if (!ok) {char msg[16384]{};glGetProgramInfoLog(prog,sizeof msg,nullptr,msg);std::fprintf(stderr,"%s\n",msg);return 1;}
    glUseProgram(prog);
    auto in=read(argv[2]);assert(!in.empty()&&in.size()%16==0);
    const int w=int(in.size()/16);
    GLuint src, dst, fbo;
    glActiveTexture(GL_TEXTURE0);
    glGenTextures(1,&src);glBindTexture(GL_TEXTURE_2D,src);
    glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA32F,w,1);
    glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w,1,GL_RGBA,GL_FLOAT,in.data());
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
    // Assign every active sampler a type-compatible unit (GLES requires this even
    // when the reference fragment branch does not read the legacy samplers).
    glUniform1i(glGetUniformLocation(prog,"uD76Linear"),0);
    GLuint dummy3d;glGenTextures(1,&dummy3d);
    for (int unit : {3,4}) {
        glActiveTexture(GL_TEXTURE0+unit);
        glBindTexture(GL_TEXTURE_3D,dummy3d);
    }
    glTexStorage3D(GL_TEXTURE_3D,1,GL_RGBA8,1,1,1);
    glTexParameteri(GL_TEXTURE_3D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
    glUniform1i(glGetUniformLocation(prog,"uPaperLutC1"),3);
    glUniform1i(glGetUniformLocation(prog,"uPaperLutC2"),4);
    glUniform4f(glGetUniformLocation(prog,"uCropRect"),0,0,1,1);
    glActiveTexture(GL_TEXTURE1);
    glGenTextures(1,&dst);glBindTexture(GL_TEXTURE_2D,dst);
    glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA32F,w,1);
    glGenFramebuffers(1,&fbo);glBindFramebuffer(GL_FRAMEBUFFER,fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,dst,0);
    assert(glCheckFramebufferStatus(GL_FRAMEBUFFER)==GL_FRAMEBUFFER_COMPLETE);
    glViewport(0,0,w,1);
    std::ofstream D(std::string(argv[3])+"-D.f32",std::ios::binary), C(std::string(argv[3])+"-display.f32",std::ios::binary);
    std::vector<float> readback(w*4);
    for (float minutes : {6.f,7.5f,8.75f,10.f}) {
        glUniform1f(glGetUniformLocation(prog,"uD76Minutes"),minutes);
        for (int density : {1,0}) {
            glUniform1i(glGetUniformLocation(prog,"uDensityOnly"),density);
            glDrawArrays(GL_TRIANGLES,0,3);
            glReadPixels(0,0,w,1,GL_RGBA,GL_FLOAT,readback.data());
            assert(glGetError()==GL_NO_ERROR);
            (density ? D : C).write(reinterpret_cast<const char*>(readback.data()),w*16);
        }
    }
    D.close();C.close();glFinish();std::_Exit(0);
}

