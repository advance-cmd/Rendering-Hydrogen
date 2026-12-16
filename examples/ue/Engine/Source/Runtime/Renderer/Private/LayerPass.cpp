// Index fixture only. This file is never compiled or executed.
IMPLEMENT_GLOBAL_SHADER(LayerPreview, "/Engine/Private/LayerPass.usf", "ShadeLayer", SF_Pixel);

void Configure(ExampleEnvironment& env)
{
    env.SetDefine("USE_LAYER_TINT", 1);
}
