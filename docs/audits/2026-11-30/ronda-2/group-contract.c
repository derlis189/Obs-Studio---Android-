/* Isolated-process actual-libobs source-graph contract test. No graphics/capture/network. */
#include <obs.h>
#include <util/platform-android.h>
#include <stdio.h>
#include <string.h>
#define CHECK(x) do { if (!(x)) { fprintf(stderr,"HARNESS_FAIL line=%d\n",__LINE__); return 2; } } while (0)
static bool without_groups(void *p, obs_source_t *s) { (void)p; return !obs_source_is_group(s); }
int main(int argc, char **argv) {
    CHECK(argc==5);
    CHECK(obs_android_set_paths(argv[2],argv[3],argv[4]));
    CHECK(obs_startup("en-US",argv[2],NULL));
    struct obs_audio_info audio={48000,SPEAKERS_STEREO}; CHECK(obs_reset_audio(&audio));
    char fixture[512]; snprintf(fixture,sizeof(fixture),"%s/collection.json",argv[2]);
    if (!strcmp(argv[1],"build")) {
        obs_scene_t *program=obs_scene_create("Program");
        obs_scene_t *child=obs_scene_create("Child"); CHECK(program && child);
        obs_sceneitem_t *item=obs_scene_add_group(program,"Group"); CHECK(item);
        obs_scene_t *group=obs_sceneitem_group_get_scene(item); CHECK(group);
        CHECK(obs_scene_add(group,obs_scene_get_source(child)));
        obs_data_array_t *sources=obs_save_sources_filtered(without_groups,NULL); CHECK(sources);
        obs_data_t *saved_group=obs_save_source(obs_scene_get_source(group)); CHECK(saved_group);
        obs_data_array_t *groups=obs_data_array_create(); obs_data_array_push_back(groups,saved_group);
        obs_data_t *root=obs_data_create(); obs_data_set_array(root,"sources",sources); obs_data_set_array(root,"groups",groups);
        CHECK(obs_scene_find_source(program,"Group"));
        CHECK(obs_data_save_json_safe(root,fixture,"tmp","bak"));
        puts("GROUP_FIXTURE_CREATED group_reference=present groups_array=1");
        return 0;
    }
    obs_data_t *root=obs_data_create_from_json_file(fixture); CHECK(root);
    obs_data_array_t *sources=obs_data_get_array(root,"sources"); CHECK(sources);
    obs_data_array_t *groups=obs_data_get_array(root,"groups"); CHECK(groups);
    const bool control=!strcmp(argv[1],"control");
    if (control) obs_data_array_push_back_array(sources,groups);
    /* Current Flutter passes sources only. Qt passes sources+groups. */
    obs_load_sources(sources,NULL,NULL);
    obs_source_t *program=obs_get_source_by_name("Program"); CHECK(program);
    obs_scene_t *scene=obs_scene_from_source(program); CHECK(scene);
    const bool found=obs_scene_find_source(scene,"Group")!=NULL;
    obs_data_t *resaved=obs_save_source(program);
    obs_data_t *settings=obs_data_get_obj(resaved,"settings");
    obs_data_array_t *items=obs_data_get_array(settings,"items");
    printf("GROUP_CONTRACT_%s group_found=%d resaved_program_items=%zu groups_array=%zu graphics=not_started network=not_started\n",control?"CONTROL":"REPRO",found,obs_data_array_count(items),obs_data_array_count(groups));
    /* Each invocation exits its own process: this tests load/save contract, not OBS shutdown. */
    return found==control ? 0 : 1;
}
