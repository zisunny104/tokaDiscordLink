package dev.toka.discord.plan;
import com.djrapitops.plan.capability.CapabilityService;
import com.djrapitops.plan.extension.*;
import com.djrapitops.plan.extension.annotation.*;
import com.djrapitops.plan.extension.builder.ExtensionDataBuilder;
import com.djrapitops.plan.extension.icon.Color;
import com.djrapitops.plan.extension.icon.Family;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Function;
@PluginInfo(name="tokaDiscordLink",iconName="link")
public final class PlanExtension implements DataExtension,AutoCloseable {
 private final Predicate<UUID> bound;private final java.util.function.IntSupplier count;private final Function<String,String> text;private volatile boolean active=true;
 private ExtensionService registered;
 public PlanExtension(Predicate<UUID> bound,Function<String,String> text){this(bound,null,text);}
 public PlanExtension(Predicate<UUID> bound,java.util.function.IntSupplier count,Function<String,String> text){this.bound=bound;this.count=count;this.text=text;}
 public boolean register(){if(!CapabilityService.getInstance().hasCapability("DATA_EXTENSION_BUILDER_API"))return false;
  ExtensionService service=ExtensionService.getInstance();if(service.register(this).isEmpty())return false;registered=service;return true;}
 public boolean snapshot(UUID id){if(!active)throw new NotReadyException();return bound.test(id);}
 @Override public CallEvents[] callExtensionMethodsOn(){return new CallEvents[]{CallEvents.PLAYER_JOIN,CallEvents.PLAYER_LEAVE,CallEvents.PLAYER_PERIODICAL,CallEvents.SERVER_EXTENSION_REGISTER,CallEvents.SERVER_PERIODICAL};}
 @DataBuilderProvider public ExtensionDataBuilder player(UUID id){var b=newExtensionDataBuilder();
  return b.addValue(Boolean.class,b.valueBuilder(text.apply("plan.bound")).icon("link",Family.SOLID,Color.INDIGO).priority(100).showInPlayerTable().buildBoolean(snapshot(id)));}
 @DataBuilderProvider public ExtensionDataBuilder server(){if(!active)throw new NotReadyException();var b=newExtensionDataBuilder();
  if(count!=null)b.addValue(Long.class,b.valueBuilder(text.apply("plan.boundCount")).icon("link",Family.SOLID,Color.INDIGO).priority(100).buildNumber((long)count.getAsInt()));
  return b;}
 @Override public void close(){active=false;if(registered!=null){registered.unregister(this);registered=null;}}
}
