set -eu
W=$(mktemp -d); O=$PWD/sigs.txt; : > "$O"
V=$(curl -sf https://piston-meta.mojang.com/mc/game/version_manifest_v2.json | jq -r '.versions[]|select(.id=="26.4").url')
curl -sf -o $W/mc.jar "$(curl -sf $V | jq -r .downloads.client.url)"
curl -sf -o $W/fapi.jar https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.169.4+26.4/fabric-api-0.169.4+26.4.jar
unzip -qo $W/fapi.jar 'META-INF/jars/*' -d $W/f
M=https://maven.maxhenkel.de/repository/public/de/maxhenkel/voicechat/voicechat-api
VC=$(curl -sf $M/maven-metadata.xml | grep -o '<version>2\.6\.[0-9]*</version>' | sed 's/<[^>]*>//g' | sort -V | tail -1)
curl -sf -o $W/vc.jar $M/$VC/voicechat-api-$VC.jar
echo "VOICECHAT_API $VC" >> "$O"
CP="$W/mc.jar:$W/vc.jar:$(ls $W/f/META-INF/jars/*.jar | tr '\n' ':')"
unzip -Z1 $W/mc.jar | sed -n 's/\.class$//p' | grep -v '\$' > $W/all
for n in Recipe PlacementInfo Ingredient ShapedRecipe ShapelessRecipe NormalCraftingRecipe PlayerChatMessage EntityRenderers EntityTypeTest PlayerList Enemy CompoundTag ItemInstance ItemLike BlockBehaviour 'BlockBehaviour$BlockStateBase' PathfinderMob Mob LivingEntity Entity EntityType 'EntityType$Builder' MoveControl PathNavigation GoalSelector Goal FloatGoal MeleeAttackGoal FollowMobGoal LookAtPlayerGoal RandomLookAroundGoal OpenDoorGoal AttributeSupplier 'AttributeSupplier$Builder' Attributes ServerLevel Level BlockState Block ItemStack Item Items Blocks SimpleContainer ItemEntity Player ServerPlayer Component Identifier ResourceKey Registry BuiltInRegistries Registries RecipeManager CraftingRecipe CraftingInput RecipeHolder RecipeMap CraftingMenu HumanoidMobRenderer HumanoidModel HumanoidRenderState MobRenderer LivingEntityRenderer EntityRendererProvider 'EntityRendererProvider$Context' ModelLayers EquipmentSlot MinecraftServer CommandSourceStack Commands ValueInput ValueOutput BlockPos Vec3 Monster EntitySpawnReason DamageSources Food FoodProperties DataComponents Inventory; do
  c=$(grep -E "/$(printf '%s' "${n%%\$*}")$" $W/all | grep -E '^(net|com/mojang)' | head -1 || true)
  [ -z "$c" ] && { echo "MISSING $n" >> "$O"; continue; }
  case "$n" in *'$'*) c="$c\$${n#*\$}";; esac
  javap -cp "$CP" "${c//\//.}" | grep -v '^Compiled' >> "$O" || echo "FAIL $n" >> "$O"
done
for j in $W/f/META-INF/jars/*.jar; do unzip -Z1 $j | grep -E '(ServerTickEvents|ServerLifecycleEvents|ServerMessageEvents|ServerLivingEntityEvents|ServerMessageEvents\$ChatMessage|ServerPlayConnectionEvents|CommandRegistrationCallback|FabricDefaultAttributeRegistry|EntityRendererRegistry|ModelLayerRegistry|UseEntityCallback)\.class$' | sed 's/\.class$//;s#/#.#g' | while read c; do javap -cp "$CP" $c | grep -v '^Compiled' >> "$O"; done; done
unzip -Z1 $W/vc.jar | grep -E '(VoicechatPlugin|VoicechatApi|VoicechatServerApi|VoicechatConnection|MicrophonePacketEvent|MicrophonePacket|EventRegistration|VoicechatServerStartedEvent|OpusDecoder|OpusEncoder|AudioPlayer|EntityAudioChannel|AudioChannel|Entity|VolumeCategory|ServerPlayer|ServerLevel)\.class$' | sed 's/\.class$//;s#/#.#g' | while read c; do javap -cp "$CP" $c | grep -v '^Compiled' >> "$O"; done
git config user.name ci; git config user.email ci@users.noreply.github.com
git add sigs.txt; git commit -qm sigs; git push -q origin HEAD:ci-probe
