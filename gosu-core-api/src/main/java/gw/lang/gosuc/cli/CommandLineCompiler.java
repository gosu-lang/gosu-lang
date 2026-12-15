package gw.lang.gosuc.cli;

import gw.internal.ext.com.beust.jcommander.JCommander;
import gw.lang.Gosu;
import gw.lang.gosuc.GosucUtil;
import gw.lang.gosuc.simple.GosuCompiler;
import gw.lang.gosuc.simple.ICompilerDriver;
import gw.lang.gosuc.simple.IGosuCompiler;
import gw.lang.gosuc.simple.SoutCompilerDriver;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import manifold.util.JreUtil;
import manifold.util.NecessaryEvilUtil;

public class CommandLineCompiler
{
  public static void main( String[] args )
  {
    int exitCode = runCompiler( args );
    System.exit( exitCode );
  }

  /**
   * Run the compiler without calling System.exit(), suitable for testing
   *
   * @param args command line arguments
   * @return exit code (0 for success, non-zero for failure)
   */
  public static int runCompiler( String[] args )
  {
    int exitCode;
    CommandLineOptions options = new CommandLineOptions();
    JCommander help = JCommander.newBuilder().addObject( options ).args( args ).build();
    if( args.length == 0 || options.isHelp() )
    {
      //dump the summary when gosuc is called w/o any args
      help.setProgramName( "gosuc" );
      help.usage();
      System.out.println( "In addition, the @<filename> syntax may be used to read the above options and source files from a file" );
      return 0;
    }

    if( options.getParFactor() > 1 && options.isIncremental() )
    {
      System.out.println( "Incremental compilation cannot be run in parallel, remove -incremental or -par-factor" );
      return 1;
    }

    if( options.getParFactor() > 1 && options.getSourceFiles().size() > options.getMinParFiles() && args.length == 1 && args[0].charAt( 0 ) == '@' )
    {
      exitCode = parallelCompilation( options, args );
    }
    else
    {
      SoutCompilerDriver driver = new SoutCompilerDriver( true, !options.isNoWarn() );
      boolean thresholdExceeded = invoke( options, driver );

      //print summary
      boolean exitWithFailure = summarize( driver.getWarnings(), driver.getErrors(), options.isNoWarn() ) || thresholdExceeded;
      exitCode = exitWithFailure ? 1 : 0;
    }
    return exitCode;
  }


  /**
   * Splits the argument file of a parallel compilation into one argument file per child compiler.
   * <p>
   * Each part holds the options of the original file, without -par-factor so that the child compiles serially,
   * followed by its share of the source files: {@code srcs} is cut, in order, into {@code parFact} runs of equal
   * size, and the last run also takes the remainder. The options are everything the original file holds before
   * its first source file, so an option listed after the source files does not reach the children. The parts are
   * written next to the original, as {@code <origArgFilePath>.part<n>}.
   *
   * @param parFact         the number of parts, the value of -par-factor
   * @param origArgFilePath the path of the argument file gosuc was started with
   * @param srcs            the source files that file lists
   * @return the paths of the parts, or an empty list if there are no source files or a part could not be written
   */
  static List<String> gosucSplitArgumentFiles( int parFact, String origArgFilePath, List<String> srcs )
  {
    List<String> argsFiles = new ArrayList<>();
    if( !srcs.isEmpty() )
    {
      try
      {
        String argFile = Files.readString( Path.of( origArgFilePath ) );
        String firstSource = srcs.get( 0 );
        int endOptArgFile = argFile.indexOf( firstSource );
        String optArgFile = argFile.substring( 0, endOptArgFile );
        optArgFile = optArgFile.replaceFirst( "-par-factor\\s+" + parFact, "" );
        int startIdx = 0;
        int numFiles = srcs.size() / parFact;
        int rem = srcs.size() % parFact;
        for( int par = 0; par < parFact; par++ )
        {
          Path partArgFilePath = Path.of( origArgFilePath + ".part" + par );
          StringBuilder buf = new StringBuilder( optArgFile );
          int endIdx = startIdx + numFiles;
          if( par == parFact - 1 )
          {
            endIdx += rem;
          }
          while( startIdx < endIdx )
          {
            buf.append( srcs.get( startIdx ) ).append( '\n' );
            startIdx++;
          }
          Files.write( partArgFilePath, buf.toString().getBytes() );
          argsFiles.add( partArgFilePath.toString() );
        }

      }
      catch( IOException e )
      {
        System.out.println( "Unable to create " + parFact + " argument files:" + e );
        argsFiles = new ArrayList<>();
      }
    }
    return argsFiles;
  }

  /**
   * The environment variables a JVM reads options from.
   */
  private static final String[] JVM_OPTION_VARIABLES = {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"};

  /**
   * The JVM arguments of this process, for the child compilers. A child JVM does not inherit them, and they
   * matter to what it compiles and how: -Dcompiler.type=gw, -DcheckedArithmetic=true, the heap size. A debugger
   * agent is left out, since the children cannot share the parent's debugger connection.
   */
  private static List<String> inheritedJvmArguments()
  {
    List<String> jvmArgs = new ArrayList<>();
    for( String jvmArg : ManagementFactory.getRuntimeMXBean().getInputArguments() )
    {
      boolean isDebugger = jvmArg.startsWith( "-agentlib:jdwp" ) || jvmArg.startsWith( "-Xrunjdwp" ) || jvmArg.equals( "-Xdebug" );
      if( !isDebugger )
      {
        jvmArgs.add( jvmArg );
      }
    }
    return jvmArgs;
  }

  /**
   * Compiles the source files in several child compiler processes.
   *
   * @return the exit code: 0 if every child succeeded, 1 otherwise
   */
  private static int parallelCompilation( CommandLineOptions opts, String[] args )
  {
    // Remove @, the caller guarantees is there.
    String path = args[0].substring( 1 );
    List<String> argFiles = gosucSplitArgumentFiles( opts.getParFactor(), path, opts.getSourceFiles() );
    if( argFiles.isEmpty() )
    {
      return 1;
    }
    System.out.println( "Starting gosuc parallel compilation for " + opts.getSourceFiles().size() + " files, number of processes: " + argFiles.size() );
    // Read by the shutdown hook below while this thread may still be adding to it.
    List<Process> processes = new CopyOnWriteArrayList<>();
    Optional<String> javaBin = ProcessHandle.current().info().command();
    if( javaBin.isEmpty() )
    {
      System.out.println( "Unable to find the java bin path" );
      return 1;
    }
    List<String> jvmArgs = inheritedJvmArguments();
    // The children do not die with this process. If it exits while they run, because it is asked to stop (a
    // cancelled Gradle build) or because this method gave up early, stop them too: otherwise they go on compiling
    // into the output directory.
    Runtime.getRuntime().addShutdownHook( new Thread( () -> processes.forEach( Process::destroy ) ) );
    for( String argFile : argFiles )
    {
      List<String> cmd = new ArrayList<>();
      cmd.add( javaBin.get() );
      cmd.addAll( jvmArgs );
      cmd.add( "-cp" );
      cmd.add( System.getProperty( "java.class.path" ) );   // reuse the parent's classpath
      cmd.add( "gw.lang.gosuc.cli.CommandLineCompiler" );
      cmd.add( "@" + argFile );

      try
      {
        ProcessBuilder builder = new ProcessBuilder( cmd ).inheritIO();
        // The options these variables carry are already among the parent's JVM arguments, so a child that also
        // read the variables would get them twice, a debugger agent included.
        for( String variable : JVM_OPTION_VARIABLES )
        {
          builder.environment().remove( variable );
        }
        Process p = builder.start();
        processes.add( p );
      }
      catch( Exception e )
      {
        System.out.println( "Unable to start a gosuc invocation for argument file " + argFile + ": " + e );
        return 1;
      }
    }

    // Wait for every child, also once one has failed: a child left running would go on writing class files
    // after this compile has reported its result, and the other children's errors are worth reporting too, as
    // a serial compile does not stop at the first file with errors.
    int exitCode = 0;
    try
    {
      for( Process p : processes )
      {
        if( p.waitFor() != 0 )
        {
          exitCode = 1;
        }
      }
    }
    catch( InterruptedException e )
    {
      System.out.println( "Unable to complete all gosuc invocations" );
      exitCode = 1;
    }
    return exitCode;
  }



  public static boolean invoke( CommandLineOptions options, SoutCompilerDriver driver )
  {
    return new CommandLineCompiler().execute( options, driver );
  }

  private boolean execute( CommandLineOptions options, ICompilerDriver driver )
  {
    if( options.isVersion() )
    {
      System.out.println( "gosuc " + Gosu.getVersion() );
      return false; // No threshold exceeded, successful completion
    }

    NecessaryEvilUtil.bypassJava9Security();

    IGosuCompiler gosuc = new GosuCompiler();

    List<String> sourcepath = Arrays.asList( options.getSourcepath().split( File.pathSeparator ) );

    List<String> classpath = new ArrayList<>();
    classpath.addAll( Arrays.stream( options.getClasspath().split( File.pathSeparator ) )
                        .map( e -> new File( e ).getAbsoluteFile().toURI().toString() )
                        .collect( Collectors.toList() ) );
    if( JreUtil.isJava8() )
    {
      classpath.addAll( GosucUtil.getJreJars() );
    }
    classpath.addAll( GosucUtil.getGosuBootstrapJars() );

    if( options.isVerbose() )
    {
      System.out.println( "Initializing gosu compiler with classpath:" + classpath );
    }

    if( options.isCheckedArithmetic() )
    {
      System.setProperty( "checkedArithmetic", "true" );
    }

    gosuc.initializeGosu( sourcepath, classpath, options.getDestDir() );
    boolean thresholdExceeded;
    try
    {
      thresholdExceeded = gosuc.compile( options, driver );
    }
    finally
    {
      gosuc.uninitializeGosu();
    }
    return thresholdExceeded;
  }

  /**
   * @param warnings List of warnings
   * @param errors   List of errors
   * @param isNoWarn true if warnings are disabled
   * @return true if compilation resulted in errors, false otherwise
   */
  private static boolean summarize( List<String> warnings, List<String> errors, boolean isNoWarn )
  {
    if( isNoWarn )
    {
      System.out.printf( "\ngosuc completed with %d errors. Warnings were disabled.\n", errors.size() );
    }
    else
    {
      System.out.printf( "\ngosuc completed with %d warnings and %d errors.\n", warnings.size(), errors.size() );
    }

    return errors.size() > 0;
  }

}
